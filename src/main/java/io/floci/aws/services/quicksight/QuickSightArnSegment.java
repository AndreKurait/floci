package io.floci.aws.services.quicksight;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Nested ARN segments owned by QuickSight resources. */
public enum QuickSightArnSegment implements ArnResourcePrefix {
    DASHBOARD_VERSION("/version/");

    private final String prefix;

    QuickSightArnSegment(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
