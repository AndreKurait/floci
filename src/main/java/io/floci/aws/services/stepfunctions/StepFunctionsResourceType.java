package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum StepFunctionsResourceType implements ArnResourcePrefix {
    MAP_RUN("mapRun"),
    ACTIVITY("activity"),
    EXECUTION("execution"),
    EXPRESS_EXECUTION("express"),
    STATE_MACHINE("stateMachine"),
    AWS_SDK("aws-sdk");

    private final String typeName;
    private final String prefix;

    StepFunctionsResourceType(String typeName) {
        this.typeName = typeName;
        this.prefix = typeName + ":";
    }

    public String typeName() {
        return typeName;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
