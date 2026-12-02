package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum OpenSearchResourceType implements ArnResourcePrefix {
    DOMAIN("domain/");

    private final String prefix;

    OpenSearchResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
