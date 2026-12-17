package io.floci.aws.services.bcmpricingcalculator;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by BCM Pricing Calculator. */
public enum BcmPricingCalculatorResourceType implements ArnResourcePrefix {
    WORKLOAD_ESTIMATE("workload-estimate/");

    private final String prefix;

    BcmPricingCalculatorResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
