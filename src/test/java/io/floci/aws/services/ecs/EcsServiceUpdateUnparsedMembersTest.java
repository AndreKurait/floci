package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.CreateServiceRequest;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.UpdateServiceRequest;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The members of a service request that Floci only stores: an update names the ones it changes,
 * keeps the rest, and removes one it names as null.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcsServiceUpdateUnparsedMembersTest {

    private static final String REGION = "us-east-1";
    private static final String CLUSTER = "unparsed-cluster";
    private static final String SERVICE = "unparsed-svc";
    private static final Map<String, Object> MONITORING = Map.of("metricConfigurations",
            List.of(Map.of("resolutionSeconds", 20, "metricNames", List.of("CPUUtilization"))));
    private static final List<Map<String, Object>> VOLUMES = List.of(Map.of("name", "data"));

    private EcsService ecs;

    @BeforeEach
    void createServiceWithTwoStoredMembers() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().mock()).thenReturn(true);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        ecs = new EcsService(new RegionResolver(REGION, "000000000000"), mock(EcsContainerManager.class), config,
                mock(EcsLoadBalancerRegistrar.class), new InMemoryStorageFactory("000000000000"), null);
        ecs.initializeStorage();
        ecs.createCluster(CLUSTER, REGION);
        ContainerDefinition container = new ContainerDefinition();
        container.setName("app");
        container.setImage("app:1");
        ecs.registerTaskDefinition("unparsed-fam", List.of(container), null, null, null, null, null, List.of(), REGION);
        CreateServiceRequest create = new CreateServiceRequest();
        create.setCluster(CLUSTER);
        create.setServiceName(SERVICE);
        create.setTaskDefinition("unparsed-fam");
        Map<String, Object> members = new LinkedHashMap<>();
        members.put("monitoring", MONITORING);
        members.put("volumeConfigurations", VOLUMES);
        create.setUnparsed(members);
        ecs.createService(create, REGION);
    }

    private EcsServiceModel stored() {
        return ecs.describeServices(CLUSTER, List.of(SERVICE), REGION).getFirst();
    }

    private void update(Map<String, Object> members) {
        UpdateServiceRequest update = new UpdateServiceRequest();
        update.setCluster(CLUSTER);
        update.setService(SERVICE);
        update.setUnparsed(members);
        ecs.updateService(update, REGION);
    }

    @Test
    void anUpdateReplacesTheMembersItNamesAndKeepsTheOthers() {
        update(Map.of("monitoring", Map.of("metricConfigurations", List.of())));

        assertEquals(Map.of("metricConfigurations", List.of()), stored().getUnparsed().get("monitoring"));
        assertEquals(VOLUMES, stored().getUnparsed().get("volumeConfigurations"));
    }

    @Test
    void aMemberNamedAsNullIsRemovedAndTheOthersStay() {
        Map<String, Object> removal = new HashMap<>();
        removal.put("monitoring", null);

        update(removal);

        assertEquals(Map.of("volumeConfigurations", VOLUMES), stored().getUnparsed());
    }

    @Test
    void removingEveryStoredMemberLeavesNoneStored() {
        Map<String, Object> removal = new HashMap<>();
        removal.put("monitoring", null);
        removal.put("volumeConfigurations", null);

        update(removal);

        assertNull(stored().getUnparsed());
    }

    @Test
    void aNullForAMemberTheServiceNeverHadChangesNothing() {
        Map<String, Object> removal = new HashMap<>();
        removal.put("gatewayConnectors", null);

        update(removal);

        assertEquals(Map.of("monitoring", MONITORING, "volumeConfigurations", VOLUMES), stored().getUnparsed());
    }
}
