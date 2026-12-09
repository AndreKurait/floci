package io.floci.aws.services.verifiedpermissions;

/** Resource and identifier prefixes owned by this service. */
public enum VerifiedPermissionsIdentifierType {
    POLICY_STORE_ALIAS(VerifiedPermissionsResourceType.POLICY_STORE_ALIAS.prefix()),
    NAME("name/");

    private final String prefix;

    VerifiedPermissionsIdentifierType(String prefix) {
        this.prefix = prefix;
    }

    public String prefix() {
        return prefix;
    }
}
