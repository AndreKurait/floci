package io.floci.aws.services.rum;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource categories owned by CloudWatch RUM. */
public enum RumResourceType implements ArnResourcePrefix {
    APP_MONITOR("appmonitor");

    private final String typeName;

    RumResourceType(String typeName) {
        this.typeName = typeName;
    }

    public String typeName() {
        return typeName;
    }

    @Override
    public String prefix() {
        return typeName + "/";
    }
}
