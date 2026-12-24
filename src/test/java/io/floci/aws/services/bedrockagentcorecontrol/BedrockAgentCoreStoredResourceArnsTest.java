package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** What Bedrock AgentCore gives IAM of a resource: the ARN a request names it by, and the tags its ARN reaches. */
class BedrockAgentCoreStoredResourceArnsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String PREFIX = "arn:aws:bedrock-agentcore:" + REGION + ":" + ACCOUNT + ":";

    private final BedrockAgentCoreControlService runtimeService = mock(BedrockAgentCoreControlService.class);
    private final BedrockAgentCoreGatewayService gatewayService = mock(BedrockAgentCoreGatewayService.class);
    private final BedrockAgentCoreMemoryService memoryService = mock(BedrockAgentCoreMemoryService.class);
    private final BedrockAgentCoreHarnessRegistry harnessRegistry = mock(BedrockAgentCoreHarnessRegistry.class);
    private final BedrockAgentCoreToolsService tools = mock(BedrockAgentCoreToolsService.class);
    private final BedrockAgentCoreCredentialProviderService providers =
            mock(BedrockAgentCoreCredentialProviderService.class);
    private final RegionResolver resolver = new RegionResolver(REGION, ACCOUNT);
    private final BedrockAgentCoreStoredResourceArns stored = new BedrockAgentCoreStoredResourceArns(
            new BedrockAgentCoreTagHandler(runtimeService, gatewayService, memoryService, harnessRegistry, tools,
                    providers, resolver), resolver);

    /**
     * A runtime, a runtime endpoint, a gateway, a memory or a harness answers the tags the tag routes act on for the
     * same ARN, a qualified runtime ARN included, a tag without a value as "".
     */
    @Test
    void eachResourceTheTagRoutesServeAnswersTheTagsTheyActOn() {
        Map<String, String> unvalued = new HashMap<>();
        unvalued.put("team", null);
        when(runtimeService.getTagsByArn(REGION, PREFIX + "runtime/agent-AbCdEfGhIj")).thenReturn(unvalued);
        when(runtimeService.getTagsByArn(REGION, PREFIX + "runtime/agent-AbCdEfGhIj:DEFAULT"))
                .thenReturn(Map.of("team", "runtime"));
        when(runtimeService.getEndpointTagsByArn(REGION, PREFIX + "runtime/agent-AbCdEfGhIj/runtime-endpoint/prod"))
                .thenReturn(Map.of("stage", "prod"));
        when(gatewayService.getTagsByArn(REGION, PREFIX + "gateway/gw-1")).thenReturn(Map.of("team", "gateway"));
        when(memoryService.getTagsByArn(REGION, PREFIX + "memory/mem-AbCdEfGhIj")).thenReturn(Map.of("team", "memory"));
        when(harnessRegistry.getTagsByArn(REGION, PREFIX + "harness/h-1")).thenReturn(Map.of("team", "harness"));

        assertEquals(Map.of("team", ""), stored.storedTags(PREFIX + "runtime/agent-AbCdEfGhIj"));
        assertEquals(Map.of("team", "runtime"), stored.storedTags(PREFIX + "runtime/agent-AbCdEfGhIj:DEFAULT"));
        assertEquals(Map.of("stage", "prod"),
                stored.storedTags(PREFIX + "runtime/agent-AbCdEfGhIj/runtime-endpoint/prod"));
        assertEquals(Map.of("team", "gateway"), stored.storedTags(PREFIX + "gateway/gw-1"));
        assertEquals(Map.of("team", "memory"), stored.storedTags(PREFIX + "memory/mem-AbCdEfGhIj"));
        assertEquals(Map.of("team", "harness"), stored.storedTags(PREFIX + "harness/h-1"));
    }

    /** A custom browser, a custom code interpreter or a browser profile answers the tags its tool holds. */
    @Test
    void eachToolAnswersTheTagsItHolds() {
        when(tools.getTagsByArn(REGION, PREFIX + "browser-custom/web-AbCdEfGhIj"))
                .thenReturn(Map.of("team", "browser"));
        when(tools.getTagsByArn(REGION, PREFIX + "code-interpreter-custom/calc-AbCdEfGhIj"))
                .thenReturn(Map.of("team", "interpreter"));
        when(tools.getTagsByArn(REGION, PREFIX + "browser-profile/prof-AbCdEfGhIj")).thenReturn(Map.of());

        assertEquals(Map.of("team", "browser"), stored.storedTags(PREFIX + "browser-custom/web-AbCdEfGhIj"));
        assertEquals(Map.of("team", "interpreter"),
                stored.storedTags(PREFIX + "code-interpreter-custom/calc-AbCdEfGhIj"));
        assertEquals(Map.of(), stored.storedTags(PREFIX + "browser-profile/prof-AbCdEfGhIj"));
    }

    /**
     * The forms Floci minted before AgentCore's own ({@code agent/}, {@code agentEndpoint/}), a resource AgentCore
     * keeps no tags on, or an ARN of another service or none, answers no tags and reaches no service.
     */
    @Test
    void anArnOfAnyOtherFormAnswersNoTags() {
        for (String arn : List.of(PREFIX + "agent/0f6a2c1e:1", PREFIX + "agentEndpoint/0f6a2c1e",
                PREFIX + "workload-identity-directory/default/workload-identity/w-1",
                "arn:aws:bedrock:" + REGION + ":" + ACCOUNT + ":gateway/gw-1", "gateway/gw-1", "arn:aws")) {
            assertEquals(Map.of(), stored.storedTags(arn), arn);
        }
        verifyNoInteractions(runtimeService, gatewayService, memoryService, harnessRegistry, tools);
    }

    /** An ARN of another account, Region or partition, or one naming nothing the caller has, answers no tags. */
    @Test
    void aResourceTheCallerDoesNotHaveAnswersNoTags() {
        when(gatewayService.getTagsByArn(REGION, PREFIX + "gateway/gone"))
                .thenThrow(new AwsException("ResourceNotFoundException", "Gateway not found: gone", 404));
        when(tools.getTagsByArn(REGION, PREFIX + "browser-custom/gone-AbCdEfGhIj"))
                .thenThrow(new AwsException("ResourceNotFoundException", "Browser not found", 404));

        assertEquals(Map.of(), stored.storedTags(PREFIX + "gateway/gone"));
        assertEquals(Map.of(), stored.storedTags(PREFIX + "browser-custom/gone-AbCdEfGhIj"));
        String foreign = PREFIX.replace(ACCOUNT, "111111111111");
        assertEquals(Map.of(), stored.storedTags(foreign + "gateway/gw-1"));
        assertEquals(Map.of(), stored.storedTags(foreign + "browser-custom/web-AbCdEfGhIj"));
        assertEquals(Map.of(), stored.storedTags(PREFIX.replace("arn:aws:", "arn:aws-cn:") + "browser-custom/web-x"));
        assertEquals(Map.of(), stored.storedTags(PREFIX.replace(REGION, "us-west-2") + "memory/mem-AbCdEfGhIj"));
    }

    /** A create, whose resource there is not yet, and any other call are checked on the same ARN. */
    @Test
    void aCredentialProviderAndAWorkloadIdentityAreFoundInTheDefaultVaultAndDirectory() {
        assertEquals(Optional.of(PREFIX + "token-vault/default/apikeycredentialprovider/key-1"),
                stored.find("apikeycredentialprovider", List.of("key-1"), REGION));
        assertEquals(Optional.of(PREFIX + "token-vault/default/oauth2credentialprovider/idp-1"),
                stored.find("oauth2credentialprovider", List.of("idp-1"), REGION));
        assertEquals(Optional.of(PREFIX + "workload-identity-directory/default/workload-identity/w-1"),
                stored.find("workload-identity", List.of("w-1"), REGION));
        assertEquals(Optional.empty(), stored.find("configuration-bundle", List.of("b-1"), REGION));
    }

    /** A list names no vault or directory, and is checked on what the default one holds and on the default one. */
    @Test
    void anArnInNoParticularVaultOrDirectoryIsInTheDefaultOne() {
        assertEquals(Optional.of(PREFIX + "token-vault/default/apikeycredentialprovider/*"),
                stored.spelled(PREFIX + "token-vault/*/apikeycredentialprovider/*"));
        assertEquals(Optional.of(PREFIX + "token-vault/default"), stored.spelled(PREFIX + "token-vault/*"));
        assertEquals(Optional.of(PREFIX + "workload-identity-directory/default/workload-identity/*"),
                stored.spelled(PREFIX + "workload-identity-directory/*/workload-identity/*"));
        assertEquals(Optional.of(PREFIX + "workload-identity-directory/default"),
                stored.spelled(PREFIX + "workload-identity-directory/*"));
        assertEquals(Optional.empty(), stored.spelled(PREFIX + "token-vault/other/oauth2credentialprovider/*"));
        assertEquals(Optional.empty(), stored.spelled(PREFIX + "gateway/*"));
    }
}
