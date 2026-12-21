package io.floci.aws.services.amazonmq;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum AmazonMqResourceType implements ArnResourcePrefix {
    CONFIGURATION("configuration:"),
    BROKER("broker:");

    private final String prefix;

    AmazonMqResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
