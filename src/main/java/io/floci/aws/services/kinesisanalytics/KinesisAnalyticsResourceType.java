package io.floci.aws.services.kinesisanalytics;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by Kinesis Data Analytics. */
public enum KinesisAnalyticsResourceType implements ArnResourcePrefix {
    APPLICATION("application/");

    private final String prefix;

    KinesisAnalyticsResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
