package io.floci.aws.services.lambdaweb;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this resource category. */
public enum LambdaWebResourceType implements ArnResourcePrefix {
    RUNTIME("runtime/");

    private final String prefix;

    LambdaWebResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
