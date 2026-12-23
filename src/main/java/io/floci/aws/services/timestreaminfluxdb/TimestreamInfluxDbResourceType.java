package io.floci.aws.services.timestreaminfluxdb;

import io.floci.aws.core.common.ArnResourcePrefix;

import java.util.Arrays;

/** ARN resource kinds owned by Timestream for InfluxDB. */
public enum TimestreamInfluxDbResourceType implements ArnResourcePrefix {
    INSTANCE("db-instance"),
    CLUSTER("db-cluster"),
    PARAMETER_GROUP("db-parameter-group"),
    BACKUP("db-backup");

    private final String typeName;

    TimestreamInfluxDbResourceType(String typeName) {
        this.typeName = typeName;
    }

    public String typeName() {
        return typeName;
    }

    @Override
    public String prefix() {
        return typeName + "/";
    }

    public static TimestreamInfluxDbResourceType fromTypeName(String typeName) {
        return Arrays.stream(values()).filter(type -> type.typeName.equals(typeName)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown InfluxDB ARN resource kind: " + typeName));
    }

    /** Keep the model's escaped pattern text, which validation errors also report. */
    static String typePattern() {
        return String.join("|", Arrays.stream(values()).map(type -> type.typeName.replace("-", "\\-")).toList());
    }
}
