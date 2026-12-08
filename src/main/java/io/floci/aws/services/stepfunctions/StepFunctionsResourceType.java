package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum StepFunctionsResourceType implements ArnResourcePrefix {
    ACTIVITY("activity:"),
    EXECUTION("execution:"),
    STATE_MACHINE("stateMachine:");

    private final String prefix;

    StepFunctionsResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
