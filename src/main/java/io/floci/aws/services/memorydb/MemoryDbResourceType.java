package io.floci.aws.services.memorydb;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum MemoryDbResourceType implements ArnResourcePrefix {
    ACL("acl/"),
    USER("user/"),
    PARAMETER_GROUP("parametergroup/"),
    SUBNET_GROUP("subnetgroup/"),
    CLUSTER("cluster/");

    private final String prefix;

    MemoryDbResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
