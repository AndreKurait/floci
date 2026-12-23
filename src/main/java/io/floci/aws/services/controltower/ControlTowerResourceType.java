package io.floci.aws.services.controltower;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum ControlTowerResourceType implements ArnResourcePrefix {
    BASELINE("baseline/"),
    ENABLED_CONTROL("enabledcontrol/"),
    LANDING_ZONE("landingzone/"),
    ENABLED_BASELINE("enabledbaseline/");

    private final String prefix;

    ControlTowerResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
