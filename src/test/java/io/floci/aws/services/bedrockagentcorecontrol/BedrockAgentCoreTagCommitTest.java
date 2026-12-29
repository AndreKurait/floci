package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.bedrockagentcorecontrol.model.AgentRuntime;
import io.floci.aws.services.bedrockagentcorecontrol.model.AgentRuntimeEndpoint;
import io.floci.aws.services.bedrockagentcorecontrol.model.Gateway;
import io.floci.aws.services.bedrockagentcorecontrol.model.Harness;
import io.floci.aws.services.bedrockagentcorecontrol.model.Memory;
import io.floci.aws.testing.RefusingStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.mockito.Mockito.mock;

/**
 * Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags, for
 * every AgentCore resource that carries them.
 */
class BedrockAgentCoreTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/agent";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final RegionResolver regions = new RegionResolver(REGION, "000000000000");

    @Test
    void aRefusedRuntimeTagOrUntagLeavesTheStoredTags() {
        RefusingStore<AgentRuntime> store = new RefusingStore<>();
        BedrockAgentCoreControlService service = new BedrockAgentCoreControlService(store, regions);
        AgentRuntime runtime = service.createAgentRuntime("tagged", artifact(), network(), ROLE, null, null,
                null, null, tags(), null, REGION);
        String arn = service.arn(runtime, REGION);
        assertRefusedWritesLeaveTags(store::refuse, tags -> service.tagByArn(REGION, arn, tags),
                keys -> service.untagByArn(REGION, arn, keys), () -> service.getTagsByArn(REGION, arn));
    }

    @Test
    void aRefusedEndpointTagOrUntagLeavesTheStoredTags() {
        RefusingStore<AgentRuntime> store = new RefusingStore<>();
        BedrockAgentCoreControlService service = new BedrockAgentCoreControlService(store, regions);
        AgentRuntime runtime = service.createAgentRuntime("tagged", artifact(), network(), ROLE, null, null,
                null, null, null, REGION);
        AgentRuntimeEndpoint endpoint = service.createEndpoint(runtime.getAgentRuntimeId(), "live", null, null, tags(),
                null, REGION);
        String arn = service.endpointArn(runtime.getAgentRuntimeId(), endpoint, REGION);
        assertRefusedWritesLeaveTags(store::refuse, tags -> service.tagEndpointByArn(REGION, arn, tags),
                keys -> service.untagEndpointByArn(REGION, arn, keys), () -> service.getEndpointTagsByArn(REGION, arn));
    }

    @Test
    void aRefusedMemoryTagOrUntagLeavesTheStoredTags() {
        RefusingStore<Memory> store = new RefusingStore<>();
        BedrockAgentCoreMemoryService service = new BedrockAgentCoreMemoryService(store, regions,
                mock(BedrockAgentCoreMemoryKeys.class));
        Memory memory = service.create("tagged", 30, null, null, null, MemorySettings.NONE, tags(), null, REGION, null);
        String arn = service.arn(memory, REGION);
        assertRefusedWritesLeaveTags(store::refuse, tags -> service.tagByArn(REGION, arn, tags),
                keys -> service.untagByArn(REGION, arn, keys), () -> service.getTagsByArn(REGION, arn));
    }

    @Test
    void aRefusedGatewayTagOrUntagLeavesTheStoredTags() {
        RefusingStore<Gateway> store = new RefusingStore<>();
        BedrockAgentCoreGatewayService service = new BedrockAgentCoreGatewayService(store, regions,
                mock(BedrockAgentCoreGatewayKeys.class));
        Gateway gateway = service.create("tagged", "AWS_IAM", ROLE, null, tags(), REGION);
        String arn = service.gatewayArn(gateway, REGION);
        assertRefusedWritesLeaveTags(store::refuse, tags -> service.tagByArn(REGION, arn, tags),
                keys -> service.untagByArn(REGION, arn, keys), () -> service.getTagsByArn(REGION, arn));
    }

    @Test
    void aRefusedHarnessTagOrUntagLeavesTheStoredTags() {
        RefusingStore<Harness> store = new RefusingStore<>();
        BedrockAgentCoreHarnessRegistry registry = new BedrockAgentCoreHarnessRegistry(store, regions, MAPPER);
        ObjectNode request = MAPPER.createObjectNode();
        request.put("harnessName", "tagged");
        request.put("executionRoleArn", ROLE);
        ObjectNode requestTags = request.putObject("tags");
        tags().forEach(requestTags::put);
        Harness harness = registry.create(request, REGION).harness();
        String arn = registry.arn(harness, REGION);
        assertRefusedWritesLeaveTags(store::refuse, tags -> registry.tagByArn(REGION, arn, tags),
                keys -> registry.untagByArn(REGION, arn, keys), () -> registry.getTagsByArn(REGION, arn));
    }

    private static ObjectNode artifact() {
        ObjectNode node = MAPPER.createObjectNode();
        node.putObject("containerConfiguration").put("containerUri", "123456789012.dkr.ecr/x:latest");
        return node;
    }

    private static ObjectNode network() {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("networkMode", "PUBLIC");
        return node;
    }
}
