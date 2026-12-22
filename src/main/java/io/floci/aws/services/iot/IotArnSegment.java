package io.floci.aws.services.iot;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Nested ARN segments owned by IoT resources. */
public enum IotArnSegment implements ArnResourcePrefix {
    PACKAGE_VERSION("/version/");

    private final String prefix;

    IotArnSegment(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
