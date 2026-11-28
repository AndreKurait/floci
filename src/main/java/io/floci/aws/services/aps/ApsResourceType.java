package io.floci.aws.services.aps;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum ApsResourceType implements ArnResourcePrefix {
    RULE_GROUPS_NAMESPACE("rulegroupsnamespace/"),
    WORKSPACE("workspace/");

    private final String prefix;

    ApsResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
