package io.floci.aws.services.controlcatalog;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum ControlCatalogResourceType implements ArnResourcePrefix {
    CONTROL("control/");

    private final String prefix;

    ControlCatalogResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
