package io.floci.aws.services.firehose;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource and identifier prefixes owned by this service. */
public enum FirehoseResourceType implements ArnResourcePrefix {
    DELIVERY_STREAM("deliverystream/");

    private final String prefix;

    FirehoseResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
