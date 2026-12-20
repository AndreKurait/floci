package io.floci.aws.services.s3;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by S3; ordinary bucket and object ARNs have no type prefix. */
public enum S3ResourceType implements ArnResourcePrefix {
    ACCESS_POINT("accesspoint/"),
    REGIONAL_BUCKET("bucket/");

    private final String prefix;

    S3ResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
