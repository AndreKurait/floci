package io.floci.aws.services.s3tables;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource and identifier prefixes owned by this service. */
public enum S3TablesResourceType implements ArnResourcePrefix {
    BUCKET("bucket/"),
    TABLE("/table/"),
    NAMESPACE("/namespace/");

    private final String prefix;

    S3TablesResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
