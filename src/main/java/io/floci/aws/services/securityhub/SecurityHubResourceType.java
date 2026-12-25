package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum SecurityHubResourceType implements ArnResourcePrefix {
    PRODUCT("product/"),
    SUBSCRIPTION("subscription/"),
    FINDING_AGGREGATOR("finding-aggregator/"),
    HUB("hub/"),
    CONFIGURATION_POLICY("configuration-policy/"),
    RULESET("ruleset/"),
    INSIGHT("insight/"),
    CUSTOM_ACTION("action/custom/"),
    AUTOMATION_RULE("automation-rule/"),
    STANDARD("standards/");

    private final String prefix;

    SecurityHubResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
