package io.floci.aws.services.redshiftserverless;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum RedshiftServerlessResourceType implements ArnResourcePrefix {
    MANAGED_VPC_ENDPOINT("managedvpcendpoint/"),
    SNAPSHOT_COPY_CONFIGURATION("snapshotcopyconfiguration/"),
    USAGE_LIMIT("usagelimit/"),
    NAMESPACE("namespace/"),
    SNAPSHOT("snapshot/"),
    WORKGROUP("workgroup/");

    private final String prefix;

    RedshiftServerlessResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
