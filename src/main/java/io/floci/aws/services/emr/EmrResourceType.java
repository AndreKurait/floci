package io.floci.aws.services.emr;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource and identifier prefixes owned by this service. */
public enum EmrResourceType implements ArnResourcePrefix {
    CLUSTER("cluster/");

    private final String prefix;

    EmrResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
