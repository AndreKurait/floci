package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.SourceReadAuthorizer;
import io.floci.aws.services.iam.SourceReadAuthorizer.Refusal;
import io.floci.aws.services.lambda.model.LambdaFunction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Optional;
import java.util.Set;

/**
 * Whether an event source mapping may read its queue or stream. Lambda reads it as the function's execution role, so
 * with IAM enforcement on the role has to be one Lambda can assume ({@link LambdaExecutionRoleTrust}) and needs each
 * action of the managed policy the Lambda developer guide names for the source
 * ({@link IamAuthorizedActions#eventSourceMappingRoleActions}); a source of another account has to allow the role in
 * its own policy too. With it off, nothing is refused. The sources Floci does not poll are not asked for.
 */
@ApplicationScoped
public class EventSourceReadAccess {

    private final EmulatorConfig config;
    private final LambdaExecutionRoleTrust roleTrust;
    private final SourceReadAuthorizer sources;

    @Inject
    public EventSourceReadAccess(EmulatorConfig config, LambdaExecutionRoleTrust roleTrust,
                                 SourceReadAuthorizer sources) {
        this.config = config;
        this.roleTrust = roleTrust;
        this.sources = sources;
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

    /** Why a poll may not read {@code sourceArn} for {@code function} now, or empty when it may. */
    Optional<String> readRefusal(LambdaFunction function, String sourceArn) {
        if (!enforced()) {
            return Optional.empty();
        }
        if (roleTrust.refuses(function.getRole(), function.getFunctionArn())) {
            return Optional.of("Lambda cannot assume the role " + function.getRole() + ".");
        }
        return refusal(function.getRole(), sourceArn).map(Refusal::reason);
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
