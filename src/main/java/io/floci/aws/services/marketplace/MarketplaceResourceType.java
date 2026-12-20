package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum MarketplaceResourceType implements ArnResourcePrefix {
    DEPLOYMENT_PARAMETER("DeploymentParameter:"),
    CATALOG("AWSMarketplace/"),
    CHANGE_SET("AWSMarketplace/ChangeSet/"),
    REPORTING_DATA("AWSMarketplace/ReportingData/");

    private final String prefix;

    MarketplaceResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
