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

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.refusals;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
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
        String arn = service.createCluster("guarded", tags(), REGION).getClusterArn();

        assertRefusedWritesLeaveTags(refusals(clusters), tags -> service.tagResource(arn, tags),
                keys -> service.untagResource(arn, keys), () -> service.listTagsForResource(arn));
    }
}
