package io.floci.aws.services.networkfirewall;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum NetworkFirewallResourceType implements ArnResourcePrefix {
    FIREWALL("firewall/"),
    FIREWALL_POLICY("firewall-policy/"),
    STATEFUL_RULE_GROUP("stateful-rulegroup/"),
    STATELESS_RULE_GROUP("stateless-rulegroup/");

    private final String prefix;

    NetworkFirewallResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
