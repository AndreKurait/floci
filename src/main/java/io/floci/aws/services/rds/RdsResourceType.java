package io.floci.aws.services.rds;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource prefixes defined by RDS for ARN creation and recognition. */
public enum RdsResourceType implements ArnResourcePrefix {
    CERTIFICATE("cert:"),
    GLOBAL_CLUSTER("global-cluster:"),
    DB_PROXY_ENDPOINT("db-proxy-endpoint:"),
    EVENT_SUBSCRIPTION("es:"),
    EXPORT_TASK("export-task:"),
    INTEGRATION("integration:"),
    AUTOMATED_BACKUP("auto-backup:"),
    CLUSTER_AUTOMATED_BACKUP("cluster-auto-backup:"),
    DB_CLUSTER_ENDPOINT("cluster-endpoint:"),
    BLUE_GREEN_DEPLOYMENT("deployment:"),
    DB_INSTANCE("db:"),
    DB_CLUSTER("cluster:"),
    DB_SNAPSHOT("snapshot:"),
    DB_CLUSTER_SNAPSHOT("cluster-snapshot:"),
    DB_PARAMETER_GROUP("pg:"),
    DB_CLUSTER_PARAMETER_GROUP("cluster-pg:"),
    OPTION_GROUP("og:"),
    DB_USER("dbuser:"),
    DB_PROXY("db-proxy:"),
    DB_PROXY_TARGET_GROUP("target-group:prx-tg-"),
    DB_SUBNET_GROUP("subgrp:");

    private final String prefix;
    private final String kind;

    RdsResourceType(String prefix) {
        this.prefix = prefix;
        this.kind = prefix.substring(0, prefix.indexOf(':'));
    }

    @Override
    public String prefix() {
        return prefix;
    }

    /** The ARN kind, excluding any fixed identifier prefix such as the proxy target group's. */
    public String kind() {
        return kind;
    }

    public static RdsResourceType forKind(String kind) {
        for (RdsResourceType type : values()) {
            if (type.kind.equals(kind)) {
                return type;
            }
        }
        return null;
    }
}
