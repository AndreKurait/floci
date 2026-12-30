package io.floci.aws.services.account;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource prefixes of Account Management, and of the multi-party approval of its requests. */
public enum AccountResourceType implements ArnResourcePrefix {
    ACCOUNT("account/"),
    APPROVAL_TEAM("approval-team/"),
    APPROVAL_SESSION("session/");

    private final String prefix;

    AccountResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
