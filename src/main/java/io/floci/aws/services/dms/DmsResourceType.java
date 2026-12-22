package io.floci.aws.services.dms;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource kinds owned by Database Migration Service. */
public enum DmsResourceType implements ArnResourcePrefix {
    CERTIFICATE("cert"),
    ENDPOINT("endpoint"),
    REPLICATION_CONFIG("replication-config"),
    REPLICATION_INSTANCE("rep"),
    REPLICATION_TASK("task"),
    SUBNET_GROUP("subgrp");

    private final String typeName;
    private final String prefix;

    DmsResourceType(String typeName) {
        this.typeName = typeName;
        this.prefix = typeName + ":";
    }

    public String typeName() {
        return typeName;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
