package io.floci.aws.services.kms;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum KmsResourceType implements ArnResourcePrefix {
    ALIAS("alias/"),
    KEY("key/");

    private final String prefix;

    KmsResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
