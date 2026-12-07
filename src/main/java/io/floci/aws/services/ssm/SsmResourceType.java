package io.floci.aws.services.ssm;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum SsmResourceType implements ArnResourcePrefix {
    DOCUMENT("document/"),
    PARAMETER("parameter/"),
    PATCH_BASELINE("patchbaseline/"),
    RESOURCE_DATA_SYNC("resource-data-sync/"),
    SESSION("session/"),
    MANAGED_INSTANCE("managed-instance/"),
    ASSOCIATION("association/"),
    SERVICE_SETTING("servicesetting");

    private final String prefix;

    SsmResourceType(String prefix) {
        this.prefix = prefix;
    }

    public String typeName() {
        return prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
