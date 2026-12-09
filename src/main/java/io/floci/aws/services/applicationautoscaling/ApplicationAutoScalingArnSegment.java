package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Nested ARN segments owned by Application Auto Scaling. */
public enum ApplicationAutoScalingArnSegment implements ArnResourcePrefix {
    RESOURCE(":resource/"),
    SCHEDULED_ACTION_NAME(":scheduledActionName/"),
    POLICY_NAME(":policyName/");

    private final String prefix;

    ApplicationAutoScalingArnSegment(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
