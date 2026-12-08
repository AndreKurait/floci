package io.floci.aws.services.redshift;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum RedshiftResourceType implements ArnResourcePrefix {
    INTEGRATION("integration:"),
    DB_NAME("dbname:"),
    CLUSTER("cluster:"),
    DB_GROUP("dbgroup:"),
    DB_USER("dbuser:"),
    EVENT_SUBSCRIPTION("eventsubscription:"),
    NAMESPACE("namespace:"),
    PARAMETER_GROUP("parametergroup:"),
    SNAPSHOT("snapshot:"),
    SNAPSHOT_COPY_GRANT("snapshotcopygrant:"),
    SNAPSHOT_SCHEDULE("snapshotschedule:"),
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
