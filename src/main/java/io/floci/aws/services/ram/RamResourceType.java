package io.floci.aws.services.ram;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum RamResourceType implements ArnResourcePrefix {
    RESOURCE_SHARE_INVITATION("resource-share-invitation/"),
    PERMISSION("permission/"),
    RESOURCE_SHARE("resource-share/");

    private final String prefix;

    RamResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
