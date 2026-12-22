package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum AutoScalingResourceType implements ArnResourcePrefix {
    LAUNCH_CONFIGURATION("launchConfiguration:"),
    AUTO_SCALING_GROUP("autoScalingGroup:"),
    SCALING_POLICY("scalingPolicy:"),
    SCHEDULED_UPDATE_GROUP_ACTION("scheduledUpdateGroupAction:"),
    SCHEDULED_ACTION("scheduledAction:");

    private final String prefix;

    AutoScalingResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
