package io.floci.aws.services.fis;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource or integration target prefixes owned by this service. */
public enum FisResourceType implements ArnResourcePrefix {
    ACTION("action/");

    private final String prefix;

    FisResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
