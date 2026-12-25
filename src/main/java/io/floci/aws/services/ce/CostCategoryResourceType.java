package io.floci.aws.services.ce;

import io.floci.aws.core.common.ArnResourcePrefix;

/** The ARN resource prefix of cost categories. */
public enum CostCategoryResourceType implements ArnResourcePrefix {
    COST_CATEGORY("costcategory/");

    private final String prefix;

    CostCategoryResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
