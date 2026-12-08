package io.floci.aws.services.redshift;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum RedshiftResourceType implements ArnResourcePrefix {
    CLUSTER("cluster:"),
    DB_USER("dbuser:"),
    EVENT_SUBSCRIPTION("eventsubscription:"),
    PARAMETER_GROUP("parametergroup:"),
    SNAPSHOT("snapshot:"),
    SUBNET_GROUP("subnetgroup:");

    private final String prefix;

    RedshiftResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
