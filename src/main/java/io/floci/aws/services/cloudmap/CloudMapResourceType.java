package io.floci.aws.services.cloudmap;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource and identifier prefixes owned by this service. */
public enum CloudMapResourceType implements ArnResourcePrefix {
    NAMESPACE("namespace/"),
    SERVICE("service/");

    private final String prefix;

    CloudMapResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
