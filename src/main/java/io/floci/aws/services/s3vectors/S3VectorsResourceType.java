package io.floci.aws.services.s3vectors;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by S3 Vectors. */
public enum S3VectorsResourceType implements ArnResourcePrefix {
    BUCKET("bucket/"),
    INDEX("/index/");

    private final String prefix;

    S3VectorsResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
