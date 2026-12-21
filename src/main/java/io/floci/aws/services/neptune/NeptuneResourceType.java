package io.floci.aws.services.neptune;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource and identifier prefixes owned by this service. */
public enum NeptuneResourceType implements ArnResourcePrefix {
    DB_INSTANCE("db:"),
    CLUSTER("cluster:"),
    CLUSTER_SNAPSHOT("cluster-snapshot:");

    private final String prefix;

    NeptuneResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
