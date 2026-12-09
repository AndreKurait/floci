package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource and identifier prefixes owned by this service. */
public enum CloudFormationResourceType implements ArnResourcePrefix {
    STACK("stack/"),
    CHANGE_SET("changeSet/"),
    STACK_SET("stackset/");

    private final String prefix;

    CloudFormationResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
