package io.floci.aws.services.cloudfront;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum CloudFrontResourceType implements ArnResourcePrefix {
    DISTRIBUTION("distribution/"),
    FUNCTION("function/"),
    REALTIME_LOG_CONFIG("realtime-log-config/");

    private final String prefix;

    CloudFrontResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
