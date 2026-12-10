package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Nested ARN segments owned by Marketplace deployment parameters. */
public enum MarketplaceDeploymentArnSegment implements ArnResourcePrefix {
    CATALOG("catalogs/"),
    PRODUCT("/products/");

    private final String prefix;

    MarketplaceDeploymentArnSegment(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
