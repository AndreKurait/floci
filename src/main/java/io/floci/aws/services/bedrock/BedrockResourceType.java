package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum BedrockResourceType implements ArnResourcePrefix {
    GUARDRAIL("guardrail/"),
    FOUNDATION_MODEL("foundation-model/"),
    INFERENCE_PROFILE("inference-profile/"),
    APPLICATION_INFERENCE_PROFILE("application-inference-profile/"),
    GUARDRAIL_PROFILE("guardrail-profile/");

    private final String prefix;

    BedrockResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
