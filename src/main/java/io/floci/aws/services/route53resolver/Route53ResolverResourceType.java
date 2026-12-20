package io.floci.aws.services.route53resolver;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum Route53ResolverResourceType implements ArnResourcePrefix {
    FIREWALL_DOMAIN_LIST("firewall-domain-list/"),
    RESOLVER_ENDPOINT("resolver-endpoint/"),
    RESOLVER_RULE("resolver-rule/");

    private final String prefix;

    Route53ResolverResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
