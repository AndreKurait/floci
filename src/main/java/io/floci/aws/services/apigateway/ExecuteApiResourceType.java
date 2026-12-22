package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.ArnResourcePrefix;

/** Resource prefixes within an API's execute-api ARN. */
public enum ExecuteApiResourceType implements ArnResourcePrefix {
    AUTHORIZER("/authorizers/"),
    CONNECTIONS("/@connections");

    private final String prefix;

    ExecuteApiResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }

    /** The prefix with {@code @} percent-encoded, the form a client may send in a path. */
    public String encodedPrefix() {
        return prefix.replace("@", "%40");
    }
}
