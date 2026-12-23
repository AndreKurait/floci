package io.floci.aws.services.cloudhsmv2;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource prefixes owned by this service. */
public enum CloudHsmResourceType implements ArnResourcePrefix {
    CLUSTER("cluster/"),
    BACKUP("backup/");

    private final String prefix;

    CloudHsmResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
