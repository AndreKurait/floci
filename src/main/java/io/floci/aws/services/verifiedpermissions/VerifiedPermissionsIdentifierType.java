package io.floci.aws.services.verifiedpermissions;

/** Resource and identifier prefixes owned by this service. */
public enum VerifiedPermissionsIdentifierType {
    POLICY_STORE_ALIAS("policy-store-alias/"),
    NAME("name/");

    private final String prefix;

    VerifiedPermissionsIdentifierType(String prefix) {
        this.prefix = prefix;
    }

    public String prefix() {
        return prefix;
    }
}
