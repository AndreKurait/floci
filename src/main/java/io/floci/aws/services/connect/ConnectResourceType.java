package io.floci.aws.services.connect;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource prefixes owned by this service. */
public enum ConnectResourceType implements ArnResourcePrefix {
    INSTANCE("instance/");

    private final String prefix;

    ConnectResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
