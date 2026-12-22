package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Nested ARN segments owned by EC2 Auto Scaling. */
public enum AutoScalingArnSegment implements ArnResourcePrefix {
    LAUNCH_CONFIGURATION_NAME(":launchConfigurationName/"),
    AUTO_SCALING_GROUP_NAME(":autoScalingGroupName/"),
    POLICY_NAME(":policyName/"),
    SCHEDULED_ACTION_NAME(":scheduledActionName/");

    private final String prefix;

    AutoScalingArnSegment(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
