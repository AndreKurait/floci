package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Map;
import java.util.Optional;

/**
 * Refuses a dead-letter target or destination when it is configured, with IAM enforcement on, that the function's
 * execution role may not send to. Only what AWS's evaluation suite records Lambda refusing is refused here
 * (https://github.com/aws/aws-emulator-evaluation-suite, "does not have permissions to call"), each kind of setting
 * with the message recorded for it. Every other target is stored, and the role is asked when a record is sent
 * ({@link AsyncInvokeDestinationRouter}, {@link StreamBatchFailures}).
 */
@ApplicationScoped
public class DestinationConfigurationAccess {

    /** Where a target is set, with the services it is refused for and what the message calls the target. */
    enum Setting {
        DEAD_LETTER_CONFIG("provided", Map.of("sqs", "SQS", "sns", "SNS")),
        EVENT_INVOKE_CONFIG("function", Map.of("sqs", "{arn}", "events", "{arn}", "lambda", "{arn}", "s3", "S3")),
        EVENT_SOURCE_MAPPING("function", Map.of("sqs", "SQS", "sns", "SNS"));

        private final String role;
        private final Map<String, String> targets;

        Setting(String role, Map<String, String> targets) {
            this.role = role;
            this.targets = targets;
        }
    }

    /** What Lambda asks the role first, by the target's service. */
    private static final Map<String, String> ACTIONS = Map.of("sqs", "sqs:SendMessage", "sns", "sns:Publish",
            "events", "events:PutEvents", "lambda", "lambda:InvokeFunction", "s3", FailedBatchBucketAccess.LIST_BUCKET);

    private final ServiceRoleCallAuthorizer roles;
    private final FailedBatchBucketAccess buckets;

    @Inject
    public DestinationConfigurationAccess(ServiceRoleCallAuthorizer roles, FailedBatchBucketAccess buckets) {
        this.roles = roles;
        this.buckets = buckets;
    }

    /**
     * Refuses with {@code InvalidParameterValueException} to set {@code target}, if it is an ARN, for the function
     * {@code functionArn} names, whose execution role is {@code roleArn}.
     */
    void requireAllowed(Setting setting, String roleArn, String target, String functionArn) {
        if (!roles.enforcementEnabled() || !AwsArnUtils.isArn(target)) {
            return;
        }
        String service = AwsArnUtils.parse(target).service();
        String called = setting.targets.get(service);
        if (called == null) {
            return;
        }
        String action = ACTIONS.get(service);
        AwsArnUtils.Arn function = AwsArnUtils.parse(functionArn);
        if (refusal(service, roleArn, action, target, function).isPresent()) {
            throw new AwsException("InvalidParameterValueException", "The " + setting.role
                    + " execution role does not have permissions to call "
                    + action.substring(action.indexOf(':') + 1) + " on " + called.replace("{arn}", target), 400);
        }
    }

    /** As the record itself is sent later, so that what is accepted here is not refused then for want of a policy. */
    private Optional<String> refusal(String service, String roleArn, String action, String target,
                                     AwsArnUtils.Arn function) {
        if ("s3".equals(service)) {
            return buckets.listRefusal(roleArn, target, function.region());
        }
        try {
            roles.runWithServiceRole("lambda", roleArn, action, target, function.accountId(),
                    AwsArnUtils.regionOrDefault(target, function.region()), () -> { });
            return Optional.empty();
        } catch (AwsException refused) {
            return Optional.of(refused.getMessage());
        }
    }
}
