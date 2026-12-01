package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum BedrockResourceType implements ArnResourcePrefix {
    GUARDRAIL("guardrail/");

    private final String prefix;

    BedrockResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
