package io.floci.aws.services.docdb;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum DocDbResourceType implements ArnResourcePrefix {
    CLUSTER("cluster:"),
    DB_INSTANCE("db:"),
    CLUSTER_SNAPSHOT("cluster-snapshot:");

    private final String prefix;

    DocDbResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
