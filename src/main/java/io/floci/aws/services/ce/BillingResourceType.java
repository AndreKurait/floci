package io.floci.aws.services.ce;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum BillingResourceType implements ArnResourcePrefix {
    BILLING_VIEW("billingview/");

    private final String prefix;

    BillingResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
