package io.floci.aws.services.dsql;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum DsqlResourceType implements ArnResourcePrefix {
    CLUSTER("cluster/"),
    STREAM("/stream/");

    private final String prefix;

    DsqlResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
