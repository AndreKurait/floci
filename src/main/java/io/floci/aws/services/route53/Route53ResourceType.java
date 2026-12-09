package io.floci.aws.services.route53;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum Route53ResourceType implements ArnResourcePrefix {
    DELEGATION_SET("delegationset/"),
    HOSTED_ZONE("hostedzone/"),
    CHANGE("change/");

    private final String prefix;

    Route53ResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
