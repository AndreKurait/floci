package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum KinesisResourceType implements ArnResourcePrefix {
    STREAM("stream/"),
    CONSUMER("/consumer/");

    private final String prefix;

    KinesisResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
