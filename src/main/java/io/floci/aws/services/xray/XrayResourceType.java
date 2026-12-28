package io.floci.aws.services.xray;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum XrayResourceType implements ArnResourcePrefix {
    GROUP("group/"),
    SAMPLING_RULE("sampling-rule/");

    private final String prefix;

    XrayResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
