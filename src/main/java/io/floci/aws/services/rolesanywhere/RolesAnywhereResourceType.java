package io.floci.aws.services.rolesanywhere;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum RolesAnywhereResourceType implements ArnResourcePrefix {
    TRUST_ANCHOR("trust-anchor/"),
    PROFILE("profile/"),
    CRL("crl/"),
    ALIAS("alias/");

    private final String prefix;

    RolesAnywhereResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
