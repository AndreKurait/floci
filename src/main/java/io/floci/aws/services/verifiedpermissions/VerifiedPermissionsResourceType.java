package io.floci.aws.services.verifiedpermissions;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum VerifiedPermissionsResourceType implements ArnResourcePrefix {
    POLICY_STORE("policy-store/"),
    POLICY_STORE_ALIAS("policy-store-alias/");

    private final String prefix;

    VerifiedPermissionsResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
