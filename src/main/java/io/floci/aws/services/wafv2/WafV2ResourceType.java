package io.floci.aws.services.wafv2;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource kinds below a WAF scope in an ARN. */
public enum WafV2ResourceType implements ArnResourcePrefix {
    WEB_ACL("webacl/"),
    IP_SET("ipset/"),
    REGEX_PATTERN_SET("regexpatternset/"),
    RULE_GROUP("rulegroup/");

    private final String prefix;

    WafV2ResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
