package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource and identifier prefixes owned by this service. */
public enum CloudWatchLogsResourceType implements ArnResourcePrefix {
    LOG_GROUP("log-group:"),
    LOG_STREAM("log-stream:"),
    QUERY_RESULT("query-result:"),
    DESTINATION("destination:"),
    DELIVERY_SOURCE("delivery-source:"),
    DELIVERY_DESTINATION("delivery-destination:"),
    DELIVERY("delivery:"),
    ANOMALY_DETECTOR("anomaly-detector:");

    private final String prefix;

    CloudWatchLogsResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
