package io.floci.aws.services.lambda;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum LambdaResourceType implements ArnResourcePrefix {
    FUNCTION("function:"),
    MICROVM_IMAGE("microvm-image:"),
    NETWORK_CONNECTOR("network-connector:"),
    WEB_FUNCTION("web-function/"),
    CODE_SIGNING_CONFIG("code-signing-config:"),
    EVENT_SOURCE_MAPPING("event-source-mapping:"),
    LAYER("layer:");

    private final String prefix;

    LambdaResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
