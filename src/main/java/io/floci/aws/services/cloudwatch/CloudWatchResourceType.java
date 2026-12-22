package io.floci.aws.services.cloudwatch;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource and identifier prefixes owned by this service. */
public enum CloudWatchResourceType implements ArnResourcePrefix {
    DASHBOARD("dashboard/"),
    METRIC_STREAM("metric-stream/"),
    ALARM("alarm:"),
    INSIGHT_RULE("insight-rule/"),
    DATASET("dataset/");

    private final String prefix;

    CloudWatchResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
