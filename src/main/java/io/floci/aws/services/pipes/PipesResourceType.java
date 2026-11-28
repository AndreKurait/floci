package io.floci.aws.services.pipes;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource and identifier prefixes owned by this service. */
public enum PipesResourceType implements ArnResourcePrefix {
    PIPE("pipe/");

    private final String prefix;

    PipesResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
