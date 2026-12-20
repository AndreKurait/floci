package io.floci.aws.services.cognito;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum CognitoResourceType implements ArnResourcePrefix {
    USER_POOL("userpool/");

    private final String prefix;

    CognitoResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
