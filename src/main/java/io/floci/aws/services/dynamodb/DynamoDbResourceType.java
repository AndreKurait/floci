package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource and identifier prefixes owned by this service. */
public enum DynamoDbResourceType implements ArnResourcePrefix {
    TABLE("table/"),
    STREAM("stream/"),
    INDEX("index/");

    private final String prefix;

    DynamoDbResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
