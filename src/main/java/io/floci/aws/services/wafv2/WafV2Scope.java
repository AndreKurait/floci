package io.floci.aws.services.wafv2;

import io.floci.aws.core.common.ArnResourcePrefix;

/** WAF ARN scope prefixes; API scope names remain CLOUDFRONT and REGIONAL. */
public enum WafV2Scope implements ArnResourcePrefix {
    CLOUDFRONT("global/"),
    REGIONAL("regional/");

    private final String prefix;

    WafV2Scope(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
