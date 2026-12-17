package io.floci.aws.services.servicecatalog;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum ServiceCatalogResourceType implements ArnResourcePrefix {
    PRODUCT("product/"),
    PORTFOLIO("portfolio/"),
    STACK("stack/"),
    // Legacy provisioned-product ARNs remain valid when read from stored records.
    PROVISIONED_PRODUCT("provisionedproduct/");

    private final String prefix;

    ServiceCatalogResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
