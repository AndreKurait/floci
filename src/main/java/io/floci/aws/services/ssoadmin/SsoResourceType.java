package io.floci.aws.services.ssoadmin;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource prefixes owned by this service. */
public enum SsoResourceType implements ArnResourcePrefix {
    INSTANCE("instance/"),
    APPLICATION("application/"),
    APPLICATION_PROVIDER("applicationProvider/"),
    ACCOUNT("account/");

    private final String prefix;

    SsoResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
