package io.floci.aws.services.dlm;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum DlmResourceType implements ArnResourcePrefix {
    POLICY("policy/");

    private final String prefix;

    DlmResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
