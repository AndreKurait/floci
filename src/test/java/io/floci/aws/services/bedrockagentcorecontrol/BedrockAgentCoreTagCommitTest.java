package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.bedrockagentcorecontrol.model.AgentRuntime;
import io.floci.aws.services.bedrockagentcorecontrol.model.AgentRuntimeEndpoint;
import io.floci.aws.services.bedrockagentcorecontrol.model.Gateway;
import io.floci.aws.services.bedrockagentcorecontrol.model.Harness;
import io.floci.aws.services.bedrockagentcorecontrol.model.Memory;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags, for
 * every AgentCore resource that carries them.
 */
class BedrockAgentCoreTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/agent";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AtomicBoolean refuse = new AtomicBoolean();
    private final RegionResolver regions = new RegionResolver(REGION, "000000000000");

    private <T> InMemoryStorage<String, T> refusingStore() {
        return new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, T value) {
                if (refuse.get()) {
                    throw new IllegalStateException("the store refused the write");
                }
                super.put(key, value);
            }
        };
    }

    @Test
    void aRefusedRuntimeTagOrUntagLeavesTheStoredTags() {
        BedrockAgentCoreControlService service = new BedrockAgentCoreControlService(refusingStore(), regions);
        AgentRuntime runtime = service.createAgentRuntime("tagged", artifact(), network(), ROLE, null, null,
                null, null, tags(), null, REGION);
        String arn = service.arn(runtime, REGION);
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.tagByArn(REGION, arn, Map.of("env", "dev", "x", "y")));
        assertEquals(tags(), service.getTagsByArn(REGION, arn));
        assertThrows(IllegalStateException.class, () -> service.untagByArn(REGION, arn, List.of("owner", "env")));
        assertEquals(tags(), service.getTagsByArn(REGION, arn));

        refuse.set(false);
        service.untagByArn(REGION, arn, List.of("owner"));
        assertEquals(Map.of("env", "prod"), service.getTagsByArn(REGION, arn));
    }

    @Test
    void aRefusedEndpointTagOrUntagLeavesTheStoredTags() {
        BedrockAgentCoreControlService service = new BedrockAgentCoreControlService(refusingStore(), regions);
        AgentRuntime runtime = service.createAgentRuntime("tagged", artifact(), network(), ROLE, null, null,
                null, null, null, REGION);
        AgentRuntimeEndpoint endpoint = service.createEndpoint(runtime.getAgentRuntimeId(), "live", null, null, tags(),
                null, REGION);
        String arn = service.endpointArn(runtime.getAgentRuntimeId(), endpoint, REGION);
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagEndpointByArn(REGION, arn, Map.of("env", "dev", "x", "y")));
        assertEquals(tags(), service.getEndpointTagsByArn(REGION, arn));
        assertThrows(IllegalStateException.class,
                () -> service.untagEndpointByArn(REGION, arn, List.of("owner", "env")));
        assertEquals(tags(), service.getEndpointTagsByArn(REGION, arn));

        refuse.set(false);
        service.untagEndpointByArn(REGION, arn, List.of("owner"));
        assertEquals(Map.of("env", "prod"), service.getEndpointTagsByArn(REGION, arn));
    }

    @Test
    void aRefusedMemoryTagOrUntagLeavesTheStoredTags() {
        BedrockAgentCoreMemoryService service = new BedrockAgentCoreMemoryService(refusingStore(), regions,
                mock(BedrockAgentCoreMemoryKeys.class));
        Memory memory = service.create("tagged", 30, null, null, null, MemorySettings.NONE, tags(), null, REGION, null);
        String arn = service.arn(memory, REGION);
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.tagByArn(REGION, arn, Map.of("env", "dev", "x", "y")));
        assertEquals(tags(), service.getTagsByArn(REGION, arn));
        assertThrows(IllegalStateException.class, () -> service.untagByArn(REGION, arn, List.of("owner", "env")));
        assertEquals(tags(), service.getTagsByArn(REGION, arn));

        refuse.set(false);
        service.untagByArn(REGION, arn, List.of("owner"));
        assertEquals(Map.of("env", "prod"), service.getTagsByArn(REGION, arn));
    }

    @Test
    void aRefusedGatewayTagOrUntagLeavesTheStoredTags() {
        BedrockAgentCoreGatewayService service = new BedrockAgentCoreGatewayService(refusingStore(), regions,
                mock(BedrockAgentCoreGatewayKeys.class));
        Gateway gateway = service.create("tagged", "AWS_IAM", ROLE, null, tags(), REGION);
        String arn = service.gatewayArn(gateway, REGION);
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.tagByArn(REGION, arn, Map.of("env", "dev", "x", "y")));
        assertEquals(tags(), service.getTagsByArn(REGION, arn));
        assertThrows(IllegalStateException.class, () -> service.untagByArn(REGION, arn, List.of("owner", "env")));
        assertEquals(tags(), service.getTagsByArn(REGION, arn));

        refuse.set(false);
        service.untagByArn(REGION, arn, List.of("owner"));
        assertEquals(Map.of("env", "prod"), service.getTagsByArn(REGION, arn));
    }

    @Test
    void aRefusedHarnessTagOrUntagLeavesTheStoredTags() {
        BedrockAgentCoreHarnessRegistry registry = new BedrockAgentCoreHarnessRegistry(refusingStore(), regions, MAPPER);
        ObjectNode request = MAPPER.createObjectNode();
        request.put("harnessName", "tagged");
        request.put("executionRoleArn", ROLE);
        ObjectNode requestTags = request.putObject("tags");
        tags().forEach(requestTags::put);
        Harness harness = registry.create(request, REGION).harness();
        String arn = registry.arn(harness, REGION);
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> registry.tagByArn(REGION, arn, Map.of("env", "dev", "x", "y")));
        assertEquals(tags(), registry.getTagsByArn(REGION, arn));
        assertThrows(IllegalStateException.class, () -> registry.untagByArn(REGION, arn, List.of("owner", "env")));
        assertEquals(tags(), registry.getTagsByArn(REGION, arn));

        refuse.set(false);
        registry.untagByArn(REGION, arn, List.of("owner"));
        assertEquals(Map.of("env", "prod"), registry.getTagsByArn(REGION, arn));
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

    private static Map<String, String> tags() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        return tags;
    }
}
