package io.floci.aws.services.resourceexplorer2;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum ResourceExplorer2ResourceType implements ArnResourcePrefix {
    VIEW("view/"),
    MANAGED_VIEW("managed-view/"),
    INDEX("index/");

    private final String prefix;

    ResourceExplorer2ResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
