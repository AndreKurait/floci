package io.floci.aws.services.quicksight;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum QuickSightResourceType implements ArnResourcePrefix {
    DASHBOARD("dashboard/"),
    DATA_SET("dataset/"),
    DATA_SOURCE("datasource/"),
    USER("user/"),
    NAMESPACE("namespace/"),
    GROUP("group/"),
    INGESTION("ingestion/");

    private final String prefix;

    QuickSightResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }

    public String typeName() {
        return prefix.substring(0, prefix.length() - 1);
    }
}
