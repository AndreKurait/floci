package io.floci.aws.services.transfer;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum TransferResourceType implements ArnResourcePrefix {
    SERVER("server/"),
    USER("user/");

    private final String prefix;

    TransferResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
