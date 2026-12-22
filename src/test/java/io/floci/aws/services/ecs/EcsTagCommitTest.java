package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.model.EcsCluster;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * The tags of a cluster are an authorization input IAM reads from the stored cluster: a store that refuses a tag write
 * must leave the tags it reads unchanged. The tag writers set the new tags on the stored cluster and then stored it.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcsTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private AccountAwareStorageBackend<EcsCluster> clusters;
    private EcsService service;

    @BeforeEach
    void setUp() {
        clusters = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().mock()).thenReturn(false);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        service = new EcsService(new RegionResolver(REGION, ACCOUNT), mock(EcsContainerManager.class), config,
                mock(EcsLoadBalancerRegistrar.class),
                new InMemoryStorageFactory(ACCOUNT).withStore("ecs-clusters.json", clusters), null);
        service.initializeStorage();
    }

    @Test
    void aRefusedClusterTagOrUntagWriteLeavesTheTagsIamReads() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        String arn = service.createCluster("guarded", tags, REGION).getClusterArn();
        doThrow(new IllegalStateException("the store refused the write")).when(clusters).put(any(), any());

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(arn, Map.of("env", "dev", "extra", "x")));
        assertEquals(tags, service.listTagsForResource(arn));
        assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("owner", "env")));
        assertEquals(tags, service.listTagsForResource(arn));

        doCallRealMethod().when(clusters).put(any(), any());
        service.untagResource(arn, List.of("owner"));
        assertEquals(Map.of("env", "prod"), service.listTagsForResource(arn));
    }
}
