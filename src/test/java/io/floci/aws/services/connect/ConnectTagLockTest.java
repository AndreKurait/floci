package io.floci.aws.services.connect;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.connect.model.ConnectInstance;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.InMemoryStorageFactory;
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
 * A tag write reads the stored instance, changes its tags and stores it, and a failed store gives it its old tags
 * back: two such writes of one instance must not interleave, and another write of the instance takes the same lock.
 */
class ConnectTagLockTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    @ParameterizedTest
    @ValueSource(strings = {"untag", "updateAttribute"})
    void aWriteOfTheInstanceWaitsForATagWriteInFlight(String other) throws Exception {
        ParkingStore<ConnectInstance> store = new ParkingStore<>();
        ConnectService service = new ConnectService(
                new InMemoryStorageFactory(ACCOUNT).withStore("connect-instances.json", store),
                new RegionResolver(REGION, ACCOUNT), mock(IamService.class));
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        ConnectInstance instance = service.createInstance("CONNECT_MANAGED", "tagged", null, true, false, tags, REGION);
        String arn = instance.getArn();
        store.parkNextWrite();

        assertOperationWaitsForParkedStore(store,
                () -> service.tagResource(REGION, arn, Map.of("env", "dev")),
                "untag".equals(other)
                        ? () -> service.untagResource(REGION, arn, List.of("owner"))
                        : () -> service.updateInstanceAttribute(instance.getId(), "INBOUND_CALLS", "false", REGION));

        Map<String, String> expected = "untag".equals(other) ? Map.of("env", "dev")
                : Map.of("owner", "platform", "env", "dev");
        assertEquals(expected, service.listTags(REGION, arn));
    }
}
