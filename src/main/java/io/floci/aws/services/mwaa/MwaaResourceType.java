package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum MwaaResourceType implements ArnResourcePrefix {
    ENVIRONMENT("environment/");

    private final String prefix;

    MwaaResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
