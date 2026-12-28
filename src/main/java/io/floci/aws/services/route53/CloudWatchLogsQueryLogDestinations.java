package io.floci.aws.services.route53;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsResourceType;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.cloudwatch.logs.LogGroupDeliveryPolicies;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * The log groups of this emulator's CloudWatch Logs as the destination of Route 53 query logs. The group must exist in
 * the caller's account, and a CloudWatch Logs resource policy must let the Route 53 service principal write log events to
 * it, as the {@code CreateQueryLoggingConfig} reference describes for {@code InsufficientCloudWatchLogsResourcePolicy}.
 * The policy decides only with IAM enforcement on, as for every call one service makes to another's resource: with it
 * off the call is allowed, so a template that does not create the policy keeps working.
 */
@ApplicationScoped
public class CloudWatchLogsQueryLogDestinations implements Route53QueryLogDestinations {

    private static final String WRITE_ACTION = "logs:PutLogEvents";
    private static final String ALL_STREAMS_SUFFIX = ":*";

    private final CloudWatchLogsService logs;
    private final LogGroupDeliveryPolicies policies;
    private final RegionResolver regionResolver;

    @Inject
    public CloudWatchLogsQueryLogDestinations(CloudWatchLogsService logs, LogGroupDeliveryPolicies policies,
                                              RegionResolver regionResolver) {
        this.logs = logs;
        this.policies = policies;
        this.regionResolver = regionResolver;
    }

    @Override
    public void requireDeliverable(String logGroupArn, String hostedZoneId) {
        AwsArnUtils.Arn arn = AwsArnUtils.parseOrThrow(logGroupArn, () -> notALogGroup(logGroupArn));
        String logGroupPrefix = CloudWatchLogsResourceType.LOG_GROUP.prefix();
        if (!"logs".equals(arn.service()) || !arn.resource().startsWith(logGroupPrefix)) {
            throw notALogGroup(logGroupArn);
        }
        String name = arn.resource().substring(logGroupPrefix.length());
        if (name.endsWith(ALL_STREAMS_SUFFIX)) {
            name = name.substring(0, name.length() - ALL_STREAMS_SUFFIX.length());
        }
        String accountId = regionResolver.getAccountId();
        if (name.isEmpty() || !arn.accountId().equals(accountId) || !arn.partition().equals(regionResolver.getPartition())
                || !logs.logGroupExists(name, arn.region())) {
            throw new AwsException("NoSuchCloudWatchLogsLogGroup",
                    "There is no CloudWatch Logs log group with the ARN " + logGroupArn + ".", 404);
        }
        String groupArn = new AwsArnUtils.Arn(arn.partition(), "logs", arn.region(), accountId,
                logGroupPrefix + name).toString();
        String zoneArn = regionResolver.buildGlobalArn("route53", "", Route53ResourceType.HOSTED_ZONE.resource(hostedZoneId));
        if (!policies.allow("route53", WRITE_ACTION, groupArn, arn.region(), hostedZoneId, zoneArn, accountId)) {
            throw new AwsException("InsufficientCloudWatchLogsResourcePolicy",
                    "No CloudWatch Logs resource policy allows Route 53 to write to the log group " + groupArn + ".", 400);
        }
    }

    private static AwsException notALogGroup(String logGroupArn) {
        return new AwsException("InvalidInput", "The value " + logGroupArn + " is not the ARN of a CloudWatch Logs log group.",
                400);
    }
}
