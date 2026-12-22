package io.floci.aws.services.lambdaweb;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Nested ARN segments owned by Lambda runtime resources. */
public enum LambdaWebArnSegment implements ArnResourcePrefix {
    RUNTIME_VERSION("/version/");

    private final String prefix;

    LambdaWebArnSegment(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
