package io.floci.aws.services.organizations;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource or integration target prefixes owned by this service. */
public enum OrganizationsResourceType implements ArnResourcePrefix {
    ORGANIZATION("organization/"),
    ACCOUNT("account/"),
    ROOT("root/"),
    ORGANIZATIONAL_UNIT("ou/"),
    HANDSHAKE("handshake/"),
    POLICY("policy/"),
    RESOURCE_POLICY("resourcepolicy/");

    private final String prefix;

    OrganizationsResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
