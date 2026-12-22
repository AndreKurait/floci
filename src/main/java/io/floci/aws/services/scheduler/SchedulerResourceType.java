package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum SchedulerResourceType implements ArnResourcePrefix {
    SCHEDULE("schedule/"),
    SCHEDULE_GROUP("schedule-group/"),
    AWS_SDK_TARGET("aws-sdk:");

    private final String prefix;

    SchedulerResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
