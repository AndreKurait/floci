package io.floci.aws.services.s3vectors;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by S3 Vectors. */
public enum S3VectorsResourceType implements ArnResourcePrefix {
    BUCKET("bucket/"),
    INDEX("/index/");

    private final String prefix;
    private final String kind;

    S3VectorsResourceType(String prefix) {
        this.prefix = prefix;
        String resourceKind = stem();
        this.kind = resourceKind.startsWith("/") ? resourceKind.substring(1) : resourceKind;
    }

    /** The prefix without its surrounding separators. */
    public String kind() {
        return kind;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
