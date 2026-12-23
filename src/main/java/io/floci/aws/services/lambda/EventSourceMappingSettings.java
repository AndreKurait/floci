package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.lambda.model.ProvisionedPollerConfig;
import io.floci.aws.services.lambda.model.ScalingConfig;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads the settings of an event source mapping that depend on its kind of source out of a create or update request,
 * with the limits the Lambda API reference gives them. A mapping without an {@code EventSourceArn} is one to a
 * self-managed Apache Kafka cluster.
 */
final class EventSourceMappingSettings {

    private static final int DEFAULT_MAXIMUM_POLLERS = 200;
    private static final int MAX_MINIMUM_POLLERS = 200;
    private static final int MAX_POLLER_GROUP_NAME_LENGTH = 128;
    private static final Pattern POLLER_GROUP_NAME = Pattern.compile("[a-zA-Z0-9-_]*");
    private static final Set<String> SYSTEM_LOG_LEVELS = Set.of("DEBUG", "INFO", "WARN");

    private EventSourceMappingSettings() {
    }

    /** Refuses an ARN that is not of a queue, stream or cluster Floci takes a mapping for. */
    static void requireKnownSource(String eventSourceArn) {
        if (!AwsArnUtils.isArnFor(eventSourceArn, "sqs") && !LambdaService.isStreamSource(eventSourceArn)
                && !AwsArnUtils.isArnFor(eventSourceArn, "kafka", "cluster")
                && !AwsArnUtils.isArnFor(eventSourceArn, "kafka", "vpc-connection")) {
            throw invalid("Only SQS, Kinesis, DynamoDB Streams, and Amazon MSK event sources are supported.");
        }
    }

    static boolean isKafkaSource(String eventSourceArn) {
        return eventSourceArn == null || AwsArnUtils.isArnFor(eventSourceArn, "kafka");
    }

    /**
     * Provisioned mode, with the default of a number that is left out: 2 to 200 pollers for SQS and 1 to 200 for
     * Kafka. An empty {@code ProvisionedPollerConfig} is none, which is how an update switches the mode off.
     */
    static ProvisionedPollerConfig provisionedPollers(Map<String, Object> request, String eventSourceArn) {
        Map<String, Object> config = LambdaService.structureMember(request, "ProvisionedPollerConfig");
        if (config == null) {
            return null;
        }
        boolean sqs = AwsArnUtils.isArnFor(eventSourceArn, "sqs");
        if (!sqs && !isKafkaSource(eventSourceArn)) {
            throw invalid("ProvisionedPollerConfig is only supported for Amazon SQS, Amazon MSK, and self-managed "
                    + "Apache Kafka event source mappings");
        }
        if (config.values().stream().allMatch(Objects::isNull)) {
            return null;
        }
        int least = sqs ? 2 : 1;
        Integer minimum = LambdaService.boundedInteger(config.get("MinimumPollers"),
                "ProvisionedPollerConfig.MinimumPollers", least, MAX_MINIMUM_POLLERS);
        Integer maximum = LambdaService.boundedInteger(config.get("MaximumPollers"),
                "ProvisionedPollerConfig.MaximumPollers", least, sqs ? 10_000 : 2_000);
        int pollers = minimum == null ? least : minimum;
        int most = maximum == null ? DEFAULT_MAXIMUM_POLLERS : maximum;
        if (most < pollers) {
            throw invalid("ProvisionedPollerConfig.MaximumPollers must be greater than or equal to MinimumPollers");
        }
        return new ProvisionedPollerConfig(pollers, most, pollerGroupName(config, sqs));
    }

    private static String pollerGroupName(Map<String, Object> config, boolean sqs) {
        String name = text(config, "PollerGroupName", "ProvisionedPollerConfig.PollerGroupName");
        if (name == null) {
            return null;
        }
        if (sqs) {
            throw invalid("ProvisionedPollerConfig.PollerGroupName is only supported for Amazon MSK and self-managed "
                    + "Apache Kafka event source mappings");
        }
        if (name.length() > MAX_POLLER_GROUP_NAME_LENGTH || !POLLER_GROUP_NAME.matcher(name).matches()) {
            throw invalid("ProvisionedPollerConfig.PollerGroupName must have at most " + MAX_POLLER_GROUP_NAME_LENGTH
                    + " characters and match " + POLLER_GROUP_NAME.pattern());
        }
        return name.isEmpty() ? null : name;
    }

    /** "You cannot use the maximum concurrency setting and provisioned mode at the same time." */
    static void requireOneWayToScale(ScalingConfig scaling, ProvisionedPollerConfig provisioned) {
        if (scaling != null && scaling.getMaximumConcurrency() != null && provisioned != null) {
            throw invalid("ScalingConfig and ProvisionedPollerConfig cannot be used at the same time");
        }
    }

    /** The {@code SystemLogLevel} of a Kafka mapping's {@code LoggingConfig}, or {@code null} when it is empty. */
    static String systemLogLevel(Map<String, Object> request, String eventSourceArn) {
        Map<String, Object> config = LambdaService.structureMember(request, "LoggingConfig");
        if (config == null) {
            return null;
        }
        if (!isKafkaSource(eventSourceArn)) {
            throw invalid("LoggingConfig is only supported for Amazon MSK and self-managed Apache Kafka event source "
                    + "mappings");
        }
        String level = text(config, "SystemLogLevel", "LoggingConfig.SystemLogLevel");
        if (level != null && !SYSTEM_LOG_LEVELS.contains(level)) {
            throw invalid("LoggingConfig.SystemLogLevel must be DEBUG, INFO or WARN");
        }
        return level;
    }

    static String text(Map<String, Object> structure, String member, String path) {
        Object value = structure.get(member);
        if (value != null && !(value instanceof String)) {
            throw new AwsException("SerializationException", path + " must be a string or null", 400);
        }
        return (String) value;
    }

    static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValueException", message, 400);
    }
}
