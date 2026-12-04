package io.floci.aws.services.msk;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource prefixes owned by this service. */
public enum MskResourceType implements ArnResourcePrefix {
    CONFIGURATION("configuration/"),
    CLUSTER("cluster/");

    private final String prefix;

    MskResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
