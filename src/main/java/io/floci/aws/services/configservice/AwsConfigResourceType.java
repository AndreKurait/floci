package io.floci.aws.services.configservice;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum AwsConfigResourceType implements ArnResourcePrefix {
    CONFIG_RULE("config-rule/"),
    CONFIGURATION_RECORDER("configuration-recorder/"),
    CONFORMANCE_PACK("conformance-pack/"),
    AGGREGATION_AUTHORIZATION("aggregation-authorization/"),
    ORGANIZATION_CONFIG_RULE("organization-config-rule/"),
    CONFIGURATION_AGGREGATOR("config-aggregator/"),
    REMEDIATION_CONFIGURATION("remediation-configuration/"),
    STORED_QUERY("stored-query/");

    private final String prefix;

    AwsConfigResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
