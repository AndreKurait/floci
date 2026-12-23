package io.floci.aws.services.pipes;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kinesis.KinesisResourceType;
import io.floci.aws.services.pipes.model.Pipe;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * What a pipe's execution role allows the pipe. "EventBridge Pipes uses the IAM role that you specify on the pipe for
 * enrichment and target calls using the IAM principal pipes.amazonaws.com" (EventBridge User Guide, "Event source
 * permissions for Amazon EventBridge Pipes"). So with IAM enforcement on, the role must trust Pipes for the pipe and
 * allow each call; with it off, nothing is refused.
 */
@ApplicationScoped
public class PipesExecutionRole {

    private static final String PIPES_PRINCIPAL = ServicePrincipals.of("pipes");

    private final EmulatorConfig config;
    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    public PipesExecutionRole(EmulatorConfig config, ServiceRoleAuthorizer serviceRoles,
                              RoleResourceAccessAuthorizer roleAccess) {
        this.config = config;
        this.serviceRoles = serviceRoles;
        this.roleAccess = roleAccess;
    }

    boolean enforced() {
        return config.services().iam().enforcementEnabled();
    }

    /**
     * Why the role may not make the call the pipe makes to the enrichment, target or dead-letter queue {@code arn}
     * names, or empty when it may: the same request made directly, whose JSON body is {@code request}, in the pipe's
     * account and the ARN's Region. The call is the one the pages of Pipes give for the kind of target and its
     * {@code InvocationType} ({@link IamAuthorizedActions#pipeRole}), a batch call even where Floci sends one event.
     */
    Optional<String> callRefusal(Pipe pipe, String arn, String invocationType, JsonNode request) {
        return refusal(pipe, arn, owner -> {
            AwsArnUtils.Arn called = AwsArnUtils.parse(arn);
            return IamAuthorizedActions.pipeRole().call(called.service(), invocationType)
                    .map(operation -> roleAccess.requestRefusal(pipe.getRoleArn(), operation,
                            SentRequest.json(request), owner.partition(), called.region(), owner.accountId()))
                    .orElseGet(() -> Optional.of("Nothing says which call a pipe makes to " + arn + "."));
        });
    }

    /** The ARN of the stream that {@code arn}, a stream's or one of its consumers', names. */
    static String streamArn(String arn) {
        AwsArnUtils.Arn stream = AwsArnUtils.parse(arn);
        return new AwsArnUtils.Arn(stream.partition(), stream.service(), stream.region(), stream.accountId(),
                KinesisResourceType.STREAM.resource(PipesPoller.kinesisStreamName(arn))).toString();
    }

    /**
     * Why the role may not be used for the pipe at all, or what {@code permission} refuses of the pipe's account: the
     * role is missing or does not trust Pipes for the pipe, or {@code arn} is a resource of another partition or names
     * no Region or account.
     */
    private Optional<String> refusal(Pipe pipe, String arn, Function<AwsArnUtils.Arn, Optional<String>> permission) {
        if (!enforced()) {
            return Optional.empty();
        }
        String roleArn = pipe.getRoleArn();
        if (roleArn == null || roleArn.isBlank()) {
            return Optional.of("The pipe has no execution role.");
        }
        AwsArnUtils.Arn owner = AwsArnUtils.parse(pipe.getArn());
        AwsArnUtils.Arn used = AwsArnUtils.parse(arn);
        if (!owner.partition().equals(used.partition())) {
            return Optional.of(arn + " is not of the pipe's partition.");
        }
        // The pipe would use the one of its own Region or account, which the role was not checked on.
        if (used.region().isEmpty() || used.accountId().isEmpty()) {
            return Optional.of(arn + " does not name a Region and an account.");
        }
        return serviceRoles.refusal(roleArn, owner.accountId(), PIPES_PRINCIPAL, pipe.getArn(), List.of())
                .or(() -> permission.apply(owner));
    }
}
