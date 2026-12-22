package io.floci.aws.services.ecr;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum EcrResourceType implements ArnResourcePrefix {
    REPOSITORY("repository/");

    private final String prefix;

    EcrResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
