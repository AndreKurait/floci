package io.floci.aws.services.account;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource prefixes owned by Account Management. */
public enum AccountResourceType implements ArnResourcePrefix {
    ACCOUNT("account/");

    private final String prefix;

    AccountResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
