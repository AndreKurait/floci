package io.floci.aws.services.datasync;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum DataSyncResourceType implements ArnResourcePrefix {
    AGENT("agent/"),
    LOCATION("location/"),
    TASK("task/");

    private final String prefix;

    DataSyncResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
