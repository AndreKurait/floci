package io.floci.aws.services.resourcegroups;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum ResourceGroupsResourceType implements ArnResourcePrefix {
    GROUP("group/");

    private final String prefix;

    ResourceGroupsResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
