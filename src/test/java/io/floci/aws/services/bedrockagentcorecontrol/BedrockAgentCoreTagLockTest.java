package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.bedrockagentcorecontrol.model.Gateway;
import io.floci.aws.services.bedrockagentcorecontrol.model.Memory;
import io.floci.aws.testing.ParkingStore;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * A tag write reads the stored resource, changes its tags and stores it, and a failed store gives it its old tags
 * back: two such writes of one resource must not interleave, or the restore of a failed one overwrites the committed
 * change of the other. A write of the resource that stores it as well takes the same lock.
 */
class BedrockAgentCoreTagLockTest {
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/agent";
    private final RegionResolver regions = new RegionResolver(REGION, "000000000000");

    @ParameterizedTest
    @ValueSource(strings = {"untag", "update"})
    void aGatewayWriteWaitsForATagWriteInFlight(String other) throws Exception {
        ParkingStore<Gateway> store = new ParkingStore<>();
        BedrockAgentCoreGatewayService service = new BedrockAgentCoreGatewayService(store, regions,
                mock(BedrockAgentCoreGatewayKeys.class));
        Gateway gateway = service.create("tagged", "AWS_IAM", ROLE, null, tags(), REGION);
        String arn = service.gatewayArn(gateway, REGION);
        store.parkNextWrite();

        assertOperationWaitsForParkedStore(store,
                () -> service.tagByArn(REGION, arn, Map.of("env", "dev")),
                "untag".equals(other)
                        ? () -> service.untagByArn(REGION, arn, List.of("owner"))
                        : () -> service.update(gateway.getGatewayId(), "tagged", "AWS_IAM", ROLE, "described", null,
                                REGION));

        Map<String, String> expected = "untag".equals(other) ? Map.of("env", "dev") : Map.of("owner", "platform", "env", "dev");
        assertEquals(expected, service.getTagsByArn(REGION, arn));
    }

    @ParameterizedTest
    @ValueSource(strings = {"untag", "update"})
    void aMemoryWriteWaitsForATagWriteInFlight(String other) throws Exception {
        ParkingStore<Memory> store = new ParkingStore<>();
        BedrockAgentCoreMemoryService service = new BedrockAgentCoreMemoryService(store, regions,
                mock(BedrockAgentCoreMemoryKeys.class));
        Memory memory = service.create("tagged", 30, null, null, null, MemorySettings.NONE, tags(), null, REGION, null);
        String arn = service.arn(memory, REGION);
        store.parkNextWrite();

        assertOperationWaitsForParkedStore(store,
                () -> service.tagByArn(REGION, arn, Map.of("env", "dev")),
                "untag".equals(other)
                        ? () -> service.untagByArn(REGION, arn, List.of("owner"))
                        : () -> service.update(memory.getMemoryId(), "described", null, null, REGION));

        Map<String, String> expected = "untag".equals(other) ? Map.of("env", "dev") : Map.of("owner", "platform", "env", "dev");
        assertEquals(expected, service.getTagsByArn(REGION, arn));
    }

    private static Map<String, String> tags() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        return tags;
    }
}
