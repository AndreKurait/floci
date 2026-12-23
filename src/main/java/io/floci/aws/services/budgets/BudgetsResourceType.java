package io.floci.aws.services.budgets;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by Budgets. */
public enum BudgetsResourceType implements ArnResourcePrefix {
    BUDGET("budget/"),
    ACTION("/action/");

    private final String prefix;

    BudgetsResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
