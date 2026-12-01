package io.floci.aws.services.elasticache;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum ElastiCacheResourceType implements ArnResourcePrefix {
    CLUSTER("cluster:"),
    PARAMETER_GROUP("parametergroup:"),
    REPLICATION_GROUP("replicationgroup:"),
    SUBNET_GROUP("subnetgroup:"),
    USER("user:");

    private final String prefix;

    ElastiCacheResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
