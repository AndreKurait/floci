package io.floci.aws.services.ses;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum SesResourceType implements ArnResourcePrefix {
    CONFIGURATION_SET("configuration-set/"),
    IDENTITY("identity/"),
    TEMPLATE("template/");

    private final String prefix;

    SesResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
