package io.floci.aws.services.macie2;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum MacieResourceType implements ArnResourcePrefix {
    MEMBER("member/");

    private final String prefix;

    MacieResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
