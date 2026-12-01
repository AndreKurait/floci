package io.floci.aws.services.kinesisvideo;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by Kinesis Video Streams. */
public enum KinesisVideoResourceType implements ArnResourcePrefix {
    STREAM("stream/");

    private final String prefix;

    KinesisVideoResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
