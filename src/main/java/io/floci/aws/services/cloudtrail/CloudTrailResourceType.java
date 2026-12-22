package io.floci.aws.services.cloudtrail;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum CloudTrailResourceType implements ArnResourcePrefix {
    TRAIL("trail/");

    private final String prefix;

    CloudTrailResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
