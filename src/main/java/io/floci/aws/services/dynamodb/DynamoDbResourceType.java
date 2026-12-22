package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource and identifier prefixes owned by this service. */
public enum DynamoDbResourceType implements ArnResourcePrefix {
    TABLE("table"),
    STREAM("stream"),
    INDEX("index"),
    BACKUP("backup"),
    EXPORT("export"),
    IMPORT("import"),
    BULK_OPERATION("bulk-operation");

    private final String segment;
    private final String prefix;
    private final String nestedPrefix;

    DynamoDbResourceType(String segment) {
        this.segment = segment;
        this.prefix = segment + "/";
        this.nestedPrefix = "/" + prefix;
    }

    public String segment() {
        return segment;
    }

    public String nestedPrefix() {
        return nestedPrefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
