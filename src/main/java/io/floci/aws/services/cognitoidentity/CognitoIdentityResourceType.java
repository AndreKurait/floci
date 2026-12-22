package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum CognitoIdentityResourceType implements ArnResourcePrefix {
    IDENTITY_POOL("identitypool/");

    private final String prefix;

    CognitoIdentityResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
