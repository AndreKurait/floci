package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum BedrockAgentCoreResourceType implements ArnResourcePrefix {
    AGENT("agent/"),
    AGENT_ENDPOINT("agentEndpoint/"),
    GATEWAY("gateway/"),
    HARNESS("harness/"),
    MEMORY("memory/"),
    RUNTIME("runtime/"),
    WORKLOAD_IDENTITY("workload-identity-directory/default/workload-identity/");

    private final String prefix;

    BedrockAgentCoreResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
