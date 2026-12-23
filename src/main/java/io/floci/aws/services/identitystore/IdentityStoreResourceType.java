package io.floci.aws.services.identitystore;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum IdentityStoreResourceType implements ArnResourcePrefix {
    STORE("identitystore/");

    private final String prefix;

    IdentityStoreResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
