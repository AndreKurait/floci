package io.floci.aws.services.sns;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum SnsResourceType implements ArnResourcePrefix {
    PLATFORM_ENDPOINT("endpoint/"),
    PLATFORM_APPLICATION("app/");

    private final String prefix;

    SnsResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
