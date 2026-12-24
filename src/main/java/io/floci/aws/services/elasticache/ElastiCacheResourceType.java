package io.floci.aws.services.elasticache;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum ElastiCacheResourceType implements ArnResourcePrefix {
    SNAPSHOT("snapshot:"),
    CLUSTER("cluster:"),
    PARAMETER_GROUP("parametergroup:"),
    REPLICATION_GROUP("replicationgroup:"),
    SUBNET_GROUP("subnetgroup:"),
    SERVERLESS_CACHE("serverlesscache:"),
    SERVERLESS_CACHE_SNAPSHOT("serverlesscachesnapshot:"),
    USER("user:"),
    USER_GROUP("usergroup:");

    private final String prefix;

    ElastiCacheResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
