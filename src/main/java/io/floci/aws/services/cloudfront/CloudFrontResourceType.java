package io.floci.aws.services.cloudfront;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum CloudFrontResourceType implements ArnResourcePrefix {
    ORIGIN_ACCESS_CONTROL("origin-access-control/"),
    DISTRIBUTION("distribution/"),
    FUNCTION("function/"),
    REALTIME_LOG_CONFIG("realtime-log-config/"),
    KEY_VALUE_STORE("key-value-store/"),
    CONNECTION_GROUP("connection-group/"),
    DISTRIBUTION_TENANT("distribution-tenant/"),
    STREAMING_DISTRIBUTION("streaming-distribution/"),
    FIELD_LEVEL_ENCRYPTION_PROFILE("field-level-encryption-profile/"),
    FIELD_LEVEL_ENCRYPTION_CONFIG("field-level-encryption-config/"),
    VPC_ORIGIN("vpcorigin/");

    private final String prefix;

    CloudFrontResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
