package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.ArnResourcePrefix;

/** ARN resource prefixes owned by this service. */
public enum BedrockAgentCoreResourceType implements ArnResourcePrefix {
    API_KEY_CREDENTIAL_PROVIDER("token-vault/default/apikeycredentialprovider/"),
    OAUTH2_CREDENTIAL_PROVIDER("token-vault/default/oauth2credentialprovider/"),
    CODE_INTERPRETER_CUSTOM("code-interpreter-custom/"),
    CODE_INTERPRETER("code-interpreter/"),
    AGENT("agent/"),
    AGENT_ENDPOINT("agentEndpoint/"),
    BROWSER("browser/"),
    BROWSER_CUSTOM("browser-custom/"),
    BROWSER_PROFILE("browser-profile/"),
    GATEWAY("gateway/"),
    HARNESS("harness/"),
    MEMORY("memory/"),
    RUNTIME("runtime/"),
    WORKLOAD_IDENTITY("workload-identity-directory/default/workload-identity/"),
    CONFIGURATION_BUNDLE("configuration-bundle/"),
    RUNTIME_ENDPOINT("/runtime-endpoint/");

    private final String prefix;

    BedrockAgentCoreResourceType(String prefix) {
        this.prefix = prefix;
    }

    @Override
    public String prefix() {
        return prefix;
    }
}
