package io.floci.aws.services.oam;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum OamResourceType implements ArnResourcePrefix {
    SINK("sink/"),
    LINK("link/");

    private final String prefix;

    OamResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
