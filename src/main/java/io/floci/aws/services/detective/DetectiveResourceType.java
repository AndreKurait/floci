package io.floci.aws.services.detective;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum DetectiveResourceType implements ArnResourcePrefix {
    GRAPH("graph:");

    private final String prefix;

    DetectiveResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
