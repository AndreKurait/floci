package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum ApplicationAutoScalingResourceType implements ArnResourcePrefix {
    SCALABLE_TARGET("scalable-target/");

    private final String prefix;

    ApplicationAutoScalingResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
