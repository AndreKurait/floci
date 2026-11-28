package io.floci.aws.services.cloudwatch;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource and identifier prefixes owned by this service. */
public enum CloudWatchResourceType implements ArnResourcePrefix {
    ALARM("alarm:"),
    INSIGHT_RULE("insight-rule/");

    private final String prefix;

    CloudWatchResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
