package io.floci.aws.services.route53;

/** Decides whether Route 53 can send the DNS query logs of a hosted zone to a CloudWatch Logs log group. */
@FunctionalInterface
public interface Route53QueryLogDestinations {

    /**
     * Refuses a log group the zone's query logs cannot go to: {@code InvalidInput} for a value that is no log group
     * ARN, {@code NoSuchCloudWatchLogsLogGroup} for a group that does not exist, and
     * {@code InsufficientCloudWatchLogsResourcePolicy} when no CloudWatch Logs resource policy lets Route 53 write to it.
     */
    void requireDeliverable(String logGroupArn, String hostedZoneId);
}
