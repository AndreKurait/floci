package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum LicenseManagerResourceType implements ArnResourcePrefix {
    LICENSE("license:");

    private final String prefix;

    LicenseManagerResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
