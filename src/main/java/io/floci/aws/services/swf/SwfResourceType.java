package io.floci.aws.services.swf;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource kinds used by Simple Workflow. */
public enum SwfResourceType implements ArnResourcePrefix {
    DOMAIN("/domain/");

    private final String prefix;

    SwfResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
