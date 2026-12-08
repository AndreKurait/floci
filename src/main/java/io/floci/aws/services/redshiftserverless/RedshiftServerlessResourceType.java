package io.floci.aws.services.redshiftserverless;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum RedshiftServerlessResourceType implements ArnResourcePrefix {
    NAMESPACE("namespace/"),
    SNAPSHOT("snapshot/"),
    WORKGROUP("workgroup/");

    private final String prefix;

    RedshiftServerlessResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
