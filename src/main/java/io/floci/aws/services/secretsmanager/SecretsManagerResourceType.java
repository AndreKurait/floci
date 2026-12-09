package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource and identifier prefixes owned by this service. */
public enum SecretsManagerResourceType implements ArnResourcePrefix {
    SECRET("secret:");

    private final String prefix;

    SecretsManagerResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
