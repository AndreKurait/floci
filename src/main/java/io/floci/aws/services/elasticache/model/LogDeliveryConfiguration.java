package io.floci.aws.services.elasticache.model;

import io.floci.aws.core.common.AwsException;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * Where a replication group delivers one type of log: a CloudWatch Logs group or a Firehose delivery
 * stream, depending on {@code destinationType}. Floci delivers nothing, so a configuration is active
 * unless its destination is missing, when it is an error saying so in {@code message}.
 */
@RegisterForReflection
public record LogDeliveryConfiguration(String logType,
                                       String destinationType,
                                       String logGroup,
                                       String deliveryStream,
                                       String logFormat,
                                       String status,
                                       String message) {

    public static final List<String> LOG_TYPES = List.of("slow-log", "engine-log");
    public static final List<String> DESTINATION_TYPES = List.of("cloudwatch-logs", "kinesis-firehose");
    public static final List<String> LOG_FORMATS = List.of("text", "json");

    /** The checks a live account applies to a requested configuration, with its wording. */
    public void validate() {
        requireOneOf("LogType", logType, LOG_TYPES);
        requireOneOf("DestinationType", destinationType, DESTINATION_TYPES);
        requireOneOf("LogFormat", logFormat, LOG_FORMATS);
    }

    private static void requireOneOf(String field, String value, List<String> allowed) {
        if (value == null || !allowed.contains(value)) {
            throw new AwsException("InvalidParameterValue",
                    "Invalid " + field + " " + value + ". Valid values are " + String.join(", ", allowed) + ".", 400);
        }
    }

    /** This configuration settled to an error, as AWS reports a destination it cannot deliver to. */
    public LogDeliveryConfiguration failed(String reason) {
        return new LogDeliveryConfiguration(logType, destinationType, logGroup, deliveryStream, logFormat,
                "error", reason);
    }
}
