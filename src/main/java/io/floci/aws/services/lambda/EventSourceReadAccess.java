package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.SourceReadAuthorizer;
import io.floci.aws.services.iam.SourceReadAuthorizer.Refusal;
import io.floci.aws.services.lambda.EventSourceRefusals.SourceRefusal;
import io.floci.aws.services.lambda.model.LambdaFunction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Whether an event source mapping may read its queue or stream. Lambda reads it as the function's execution role, so
 * with IAM enforcement on the role has to be one Lambda can assume ({@link LambdaExecutionRoleTrust}) and needs each
 * action of the managed policy the Lambda developer guide names for the source
 * ({@link IamAuthorizedActions#eventSourceMappingRoleActions}); a source of another account has to allow the role in
 * its own policy too. With it off, nothing is refused. Of the sources Floci does not poll, a mapping is refused those
 * AWS was recorded refusing, when it is created ({@link #requireLookup}).
 */
@ApplicationScoped
public class EventSourceReadAccess {

    private final EmulatorConfig config;
    private final LambdaExecutionRoleTrust roleTrust;
    private final SourceReadAuthorizer sources;
    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    public EventSourceReadAccess(EmulatorConfig config, LambdaExecutionRoleTrust roleTrust,
                                 SourceReadAuthorizer sources, RoleResourceAccessAuthorizer roleAccess) {
        this.config = config;
        this.roleTrust = roleTrust;
        this.sources = sources;
        this.roleAccess = roleAccess;
    }

    /**
     * Refuses CreateEventSourceMapping, for an enabled mapping and a disabled one alike, with
     * {@code InvalidParameterValueException}. For a queue, measured in us-east-1 on 2026-12-20, Lambda asks for
     * ReceiveMessage, then DeleteMessage, then GetQueueAttributes, the policy's order, and names the first the role
     * lacks. For a stream the message names the same actions whichever is missing, as AWS's evaluation suite records
     * it (https://github.com/aws/aws-emulator-evaluation-suite, "Cannot access stream").
     */
    void requireReadable(String roleArn, String functionArn, String sourceArn) {
        if (!enforced()) {
            return;
        }
        roleTrust.requireAssumable(roleArn, functionArn);
        Optional<Refusal> refusal = refusal(roleArn, sourceArn);
        if (refusal.isEmpty()) {
            return;
        }
        String action = refusal.get().action();
        if (LambdaService.isStreamSource(sourceArn)) {
            throw refused("Cannot access stream " + sourceArn + ". Please ensure the role can perform the GetRecords, "
                    + "GetShardIterator, DescribeStream, " + (AwsArnUtils.isArnFor(sourceArn, "kinesis")
                            ? "DescribeStreamSummary, ListShards, and ListStreams Actions on your stream."
                            : "and ListStreams Actions on your stream in IAM."));
        }
        throw refused(action == null ? refusal.get().reason()
                : "The function execution role does not have permissions to call "
                        + action.substring(action.indexOf(':') + 1) + " on SQS");
    }

    /**
     * Refuses CreateEventSourceMapping a source Floci does not poll as AWS was recorded doing
     * ({@link EventSourceRefusals}): the role has to be allowed one of the recorded sets of actions, a broker's or a
     * cluster's own on it, and {@code secretsmanager:GetSecretValue} on each of {@code secrets}, those the mapping
     * signs in to a DocumentDB cluster with. A source no refusal is recorded for is not checked.
     */
    void requireLookup(String roleArn, String functionArn, String sourceArn, List<String> secrets) {
        Optional<SourceRefusal> recorded = EventSourceRefusals.of(sourceArn);
        if (!enforced() || recorded.isEmpty()) {
            return;
        }
        roleTrust.requireAssumable(roleArn, functionArn);
        if (recorded.get().actions().stream().noneMatch(enough -> enough.stream()
                .allMatch(action -> mayLookUp(roleArn, action, sourceArn, secrets)))) {
            throw recorded.get().exception(sourceArn);
        }
    }

    private boolean mayLookUp(String roleArn, String action, String sourceArn, List<String> secrets) {
        AwsArnUtils.Arn source = AwsArnUtils.parse(sourceArn);
        if (!action.startsWith(source.service() + ":")) {
            return secrets.stream().allMatch(secret -> mayRead(roleArn, action, secret, source.region()));
        }
        String partition = AwsArnUtils.parse(roleArn).partition();
        return SourceReadAuthorizer.unusable(partition, sourceArn).isEmpty()
                && roleAccess.failClosedResourceRefusal(roleArn, action,
                        IamAuthorizedActions.actsOnNoResourceType(action) ? "*" : sourceArn, source.region(),
                        Map.of()).isEmpty();
    }

    /** Whether the role may read {@code secret}, an ARN or a name in the role's account and {@code region}. */
    private boolean mayRead(String roleArn, String action, String secret, String region) {
        AwsArnUtils.Arn role = AwsArnUtils.parse(roleArn);
        AwsArnUtils.Arn named = AwsArnUtils.isArn(secret) ? AwsArnUtils.parse(secret)
                : new AwsArnUtils.Arn(role.partition(), "secretsmanager", region, role.accountId(), secret);
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("SecretId", secret);
        return SourceReadAuthorizer.unusable(role.partition(), named.toString()).isEmpty()
                && RequestScopes.callAsService(named.accountId(), named.region(), () -> roleAccess.requestRefusal(
                        roleArn, action, SentRequest.json(request), named.partition(), named.region(),
                        named.accountId())).isEmpty();
    }

    /** Why a poll may not read {@code sourceArn} for {@code function} now, or empty when it may. */
    Optional<String> readRefusal(LambdaFunction function, String sourceArn) {
        if (!enforced()) {
            return Optional.empty();
        }
        if (roleTrust.refuses(function.getRole(), function.getFunctionArn())) {
            return Optional.of("Lambda cannot assume the role " + function.getRole() + ".");
        }
        Optional<Refusal> refusal = AwsArnUtils.isArnFor(sourceArn, "sqs")
                ? sources.pollRefusal(function.getRole(), sourceArn,
                        IamAuthorizedActions.eventSourceMappingRoleActions("sqs"))
                : refusal(function.getRole(), sourceArn);
        return refusal.map(Refusal::reason);
    }

    private boolean enforced() {
        return config.services().iam().enforcementEnabled();
    }

    private Optional<Refusal> refusal(String roleArn, String sourceArn) {
        Set<String> read = AwsArnUtils.isArnFor(sourceArn, "kinesis")
                ? KinesisEventSourcePoller.readArns(sourceArn) : Set.of(sourceArn);
        return sources.refusal(roleArn, sourceArn, read,
                IamAuthorizedActions.eventSourceMappingRoleActions(AwsArnUtils.parse(sourceArn).service()));
    }

    private static AwsException refused(String message) {
        return new AwsException("InvalidParameterValueException", message, 400);
    }
}
