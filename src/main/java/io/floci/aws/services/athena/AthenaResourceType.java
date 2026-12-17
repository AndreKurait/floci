package io.floci.aws.services.athena;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum AthenaResourceType implements ArnResourcePrefix {
    WORKGROUP("workgroup/"),
    DATA_CATALOG("datacatalog/");

    private final String prefix;

    AthenaResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
