package io.floci.aws.services.elasticache;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerHandle;
import io.floci.aws.services.elasticache.container.ElastiCacheMemcachedContainerManager;
import io.floci.aws.services.elasticache.model.CacheCluster;
import io.floci.aws.services.elasticache.model.CacheClusterStatus;
import io.floci.aws.services.elasticache.model.CacheSubnetGroup;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ElastiCacheMemcachedServiceTest {

    static final RegionResolver REGION_RESOLVER = new RegionResolver("us-east-1", "000000000000");

    private ElastiCacheMemcachedService service;
    private ElastiCacheMemcachedContainerManager containerManager;
    private ElastiCacheProvisioningIds provisioningIds;
    private AccountAwareStorageBackend<CacheSubnetGroup> subnetGroups;
    private EmulatorConfig config;

    @BeforeEach
    void setUp() {
        containerManager = mock(ElastiCacheMemcachedContainerManager.class);
        provisioningIds = new ElastiCacheProvisioningIds();
        StorageFactory storageFactory = mock(StorageFactory.class);
        config = mock(EmulatorConfig.class);

        EmulatorConfig.ServicesConfig servicesConfig = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.ElastiCacheServiceConfig ecConfig = mock(EmulatorConfig.ElastiCacheServiceConfig.class);
        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.elasticache()).thenReturn(ecConfig);
        when(ecConfig.defaultMemcachedImage()).thenReturn("memcached:1.6");
        when(config.hostname()).thenReturn(Optional.of("localhost"));

        subnetGroups = AccountAwareStorageBackend.inMemory("000000000000");
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(inv -> AccountAwareStorageBackend.inMemory("000000000000"));
        when(storageFactory.create(eq("elasticache"), eq("elasticache-subnet-groups.json"), any())).thenAnswer(inv -> subnetGroups);
        when(containerManager.tryStart(anyString(), anyString(), any()))
                .thenReturn(new ElastiCacheContainerHandle("cid", "cluster", "localhost", 11211));

        service = new ElastiCacheMemcachedService(containerManager, storageFactory, config, provisioningIds,
                REGION_RESOLVER);
    }

    @Test
    void purgingAnAccountStopsItsClustersAndTriesAgainWhenOneDoesNotStop() {
        service.createCacheCluster(request("my-cluster"));
        when(containerManager.runs("my-cluster", "cid")).thenReturn(true);
        doThrow(new IllegalStateException("Docker did not answer")).doNothing()
                .when(containerManager).stopConfirmed("my-cluster");

        service.purgeAccount("111111111111");
        verify(containerManager, never()).stopConfirmed(anyString());
        assertThrows(IllegalStateException.class, () -> service.purgeAccount("000000000000"));
        service.purgeAccount("000000000000");

        verify(containerManager, times(2)).stopConfirmed("my-cluster");
    }

    @Test
    void purgingAnAccountLeavesAClusterThatRunsUnderTheSameIdForAnotherAccount() {
        service.createCacheCluster(request("my-cluster"));

        service.purgeAccount("000000000000");

        verify(containerManager, never()).stopConfirmed(anyString());
    }

    @Test
    void createClusterReturnsAvailableCluster() {
        CacheCluster cluster = service.createCacheCluster(request("my-cluster"));

        assertEquals("my-cluster", cluster.getCacheClusterId());
        assertEquals(CacheClusterStatus.AVAILABLE, cluster.getCacheClusterStatus());
        assertEquals("memcached", cluster.getEngine());
        assertEquals("localhost", cluster.getConfigurationEndpoint().address());
    }

    @Test
    void theSecurityGroupsOfAClusterAreReplaced() {
        service.createCacheCluster(request("my-cluster"));

        service.setSecurityGroups("my-cluster", List.of("sg-1", "sg-2"));
        assertEquals(List.of("sg-1", "sg-2"), service.getCacheCluster("my-cluster").getSecurityGroupIds());
        service.setSecurityGroups("my-cluster", List.of());
        assertEquals(List.of(), service.getCacheCluster("my-cluster").getSecurityGroupIds());
        assertEquals("CacheClusterNotFound", assertThrows(AwsException.class,
                () -> service.setSecurityGroups("never-made", List.of())).getErrorCode());
    }

    @Test
    void createClusterStoresWhatTheRequestSetForTheDescribe() {
        CacheSubnetGroup subnetGroup = new CacheSubnetGroup();
        subnetGroup.setName("my-subnets");
        subnetGroups.put("my-subnets", subnetGroup);

        service.createCacheCluster(new ElastiCacheService.CreateCacheClusterRequest(
                "sized", "memcached", null, "cache.m5.large", 3, null, null, null,
                "default.memcached1.6", "my-subnets", null, null, null, "us-east-1c",
                List.of("sg-1", "sg-2"), null, null, null, "us-east-1", null));

        // read back through a separate lookup, not the create's own return value
        CacheCluster stored = service.getCacheCluster("sized");
        assertEquals(3, stored.getNumCacheNodes());
        assertEquals("cache.m5.large", stored.getCacheNodeType());
        assertEquals("default.memcached1.6", stored.getCacheParameterGroupName());
        assertEquals("my-subnets", stored.getCacheSubnetGroupName());
        assertEquals(List.of("sg-1", "sg-2"), stored.getSecurityGroupIds());
        assertEquals("us-east-1c", stored.getPreferredAvailabilityZone());
        assertEquals("arn:aws:elasticache:us-east-1:000000000000:cluster:sized", stored.getArn());
    }

    @Test
    void createClusterStoresTheNotificationTopic() {
        service.createCacheCluster(placed("topic", 1, "arn:aws:sns:us-east-1:000000000000:alerts", null, null));

        assertEquals("arn:aws:sns:us-east-1:000000000000:alerts",
                service.getCacheCluster("topic").getNotificationTopicArn());
    }

    @Test
    void createClusterRefusesATopicThatIsNotAnSnsArn() {
        AwsException ex = assertThrows(AwsException.class, () -> service.createCacheCluster(
                placed("bad-topic", 1, "arn:aws:sqs:us-east-1:000000000000:alerts", null, null)));

        assertEquals("InvalidParameterValue", ex.getErrorCode());
        verify(containerManager, never()).tryStart(eq("bad-topic"), anyString(), any());
    }

    @Test
    void createClusterPlacesEachNodeInTheZoneTheRequestListsForIt() {
        service.createCacheCluster(placed("listed", 3, null, null,
                List.of("us-east-1c", "us-east-1a", "us-east-1c")));

        CacheCluster stored = service.getCacheCluster("listed");
        assertEquals(List.of("us-east-1c", "us-east-1a", "us-east-1c"), stored.getNodeAvailabilityZones());
        assertEquals("us-east-1c", stored.getPreferredAvailabilityZone());
    }

    @Test
    void createClusterWithOneZoneForEveryNodeKeepsTheOneZone() {
        service.createCacheCluster(placed("same-zone", 2, null, null, List.of("us-east-1b", "us-east-1b")));

        CacheCluster stored = service.getCacheCluster("same-zone");
        assertEquals("us-east-1b", stored.getPreferredAvailabilityZone());
        assertTrue(stored.getNodeAvailabilityZones().isEmpty());
    }

    @Test
    void createClusterRefusesAZoneListThatIsNotOnePerNode() {
        AwsException ex = assertThrows(AwsException.class, () -> service.createCacheCluster(
                placed("short", 3, null, null, List.of("us-east-1a", "us-east-1b"))));

        assertEquals("InvalidParameterCombination", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        verify(containerManager, never()).tryStart(eq("short"), anyString(), any());
    }

    @Test
    void createClusterSpreadsTheNodesOverTheRegionsZonesForCrossAz() {
        service.createCacheCluster(placed("spread", 4, null, "cross-az", null));

        CacheCluster stored = service.getCacheCluster("spread");
        assertEquals(List.of("us-east-1a", "us-east-1b", "us-east-1c", "us-east-1a"),
                stored.getNodeAvailabilityZones());
    }

    @Test
    void createClusterKeepsASingleNodeInOneZoneForCrossAz() {
        service.createCacheCluster(placed("lonely", 1, null, "cross-az", null));

        assertTrue(service.getCacheCluster("lonely").getNodeAvailabilityZones().isEmpty());
    }

    @Test
    void createClusterKeepsEveryNodeInOneZoneForSingleAz() {
        service.createCacheCluster(placed("together", 3, null, "single-az", null));

        CacheCluster stored = service.getCacheCluster("together");
        assertTrue(stored.getNodeAvailabilityZones().isEmpty());
        assertEquals("us-east-1a", stored.getPreferredAvailabilityZone());
    }

    @Test
    void createClusterRefusesASnapshotBecauseMemcachedHasNone() {
        ElastiCacheService.CreateCacheClusterRequest named = new ElastiCacheService.CreateCacheClusterRequest(
                "named", "memcached", null, null, 1, null, null, null, null, null, null, null, null, null, null,
                null, null, null, "us-east-1", null, null, null, null, null, null, null, "snap", null);
        ElastiCacheService.CreateCacheClusterRequest arned = new ElastiCacheService.CreateCacheClusterRequest(
                "arned", "memcached", null, null, 1, null, null, null, null, null, null, null, null, null, null,
                null, null, null, "us-east-1", null, null, null, null, null, null, null, null,
                List.of("arn:aws:s3:::seeds/data.rdb"));

        AwsException byName = assertThrows(AwsException.class, () -> service.createCacheCluster(named));
        AwsException byArn = assertThrows(AwsException.class, () -> service.createCacheCluster(arned));

        assertEquals("InvalidParameterCombination", byName.getErrorCode());
        assertEquals("InvalidParameterCombination", byArn.getErrorCode());
        verify(containerManager, never()).tryStart(eq("named"), anyString(), any());
        verify(containerManager, never()).tryStart(eq("arned"), anyString(), any());
    }

    @Test
    void createClusterRefusesAnUnknownAzMode() {
        AwsException ex = assertThrows(AwsException.class, () -> service.createCacheCluster(
                placed("odd-mode", 2, null, "multi-az", null)));

        assertEquals("InvalidParameterValue", ex.getErrorCode());
        verify(containerManager, never()).tryStart(eq("odd-mode"), anyString(), any());
    }

    @Test
    void createClusterWithNonexistentSubnetGroupThrows() {
        ElastiCacheService.CreateCacheClusterRequest req = new ElastiCacheService.CreateCacheClusterRequest(
                "missing-subnets", "memcached", null, null, null, null, null, null,
                null, "nonexistent-subnets", null, null, null, null, null, null, null, null,
                "us-east-1", null);

        AwsException ex = assertThrows(AwsException.class, () -> service.createCacheCluster(req));
        assertEquals("CacheSubnetGroupNotFoundFault", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void createClusterPreservesTags() {
        Map<String, String> tags = Map.of("env", "prod", "team", "backend");
        ElastiCacheService.CreateCacheClusterRequest req = new ElastiCacheService.CreateCacheClusterRequest(
                "tagged-cluster", "memcached", null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null,
                "us-east-1", tags);

        CacheCluster created = service.createCacheCluster(req);
        assertEquals(tags, created.getTags());

        CacheCluster stored = service.getCacheCluster("tagged-cluster");
        assertEquals(tags, stored.getTags());
    }

    @Test
    void createClusterKeepsRequestedEngineVersionAndAutoMinorVersionUpgrade() {
        CacheCluster created = service.createCacheCluster(new ElastiCacheService.CreateCacheClusterRequest(
                "pinned", "memcached", "1.5.16", null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null,
                "us-east-1", null, false));
        assertEquals("1.5.16", created.getEngineVersion());
        assertFalse(created.isAutoMinorVersionUpgrade());

        CacheCluster stored = service.getCacheCluster("pinned");
        assertEquals("1.5.16", stored.getEngineVersion());
        assertFalse(stored.isAutoMinorVersionUpgrade());
    }

    @Test
    void createClusterDefaultsAutoMinorVersionUpgradeToTrue() {
        service.createCacheCluster(request("plain-upgrade"));

        assertTrue(service.getCacheCluster("plain-upgrade").isAutoMinorVersionUpgrade());
    }

    @Test
    void createClusterDefaultsToOneNodeOfADefaultType() {
        service.createCacheCluster(request("plain"));

        CacheCluster stored = service.getCacheCluster("plain");
        assertEquals(1, stored.getNumCacheNodes());
        assertEquals("cache.t4g.micro", stored.getCacheNodeType());
        assertEquals("us-east-1a", stored.getPreferredAvailabilityZone());
    }

    @Test
    void createClusterRefusesZeroNodes() {
        AwsException ex = assertThrows(AwsException.class, () -> service.createCacheCluster(
                new ElastiCacheService.CreateCacheClusterRequest("empty", "memcached", null, null,
                        0, null, null, null, null, null, null, null, null, null, null, null, null,
                        null, "us-east-1", null)));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        verify(containerManager, never()).tryStart(eq("empty"), anyString(), any());
    }

    @Test
    void createClusterAcceptsFortyNodes() {
        service.createCacheCluster(new ElastiCacheService.CreateCacheClusterRequest("forty", "memcached",
                null, null, 40, null, null, null, null, null, null, null, null, null, null, null, null,
                null, "us-east-1", null));

        assertEquals(40, service.getCacheCluster("forty").getNumCacheNodes());
    }

    @Test
    void createClusterRefusesMoreThanFortyNodes() {
        AwsException ex = assertThrows(AwsException.class, () -> service.createCacheCluster(
                new ElastiCacheService.CreateCacheClusterRequest("too-many", "memcached", null, null,
                        41, null, null, null, null, null, null, null, null, null, null, null, null,
                        null, "us-east-1", null)));
        assertEquals("NodeQuotaForClusterExceeded", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        verify(containerManager, never()).tryStart(eq("too-many"), anyString(), any());
        assertThrows(AwsException.class, () -> service.getCacheCluster("too-many"));
    }

    @Test
    void createDuplicateClusterThrows() {
        service.createCacheCluster(request("my-cluster"));

        AwsException ex = assertThrows(AwsException.class, () -> service.createCacheCluster(request("my-cluster")));
        assertEquals("CacheClusterAlreadyExists", ex.getErrorCode());
    }

    @Test
    void createIsRefusedWhileARedisCreateHoldsTheSameIdInFlight() {
        // What a concurrent CreateReplicationGroup or redis CreateCacheCluster leaves in the
        // shared set between claiming the id and persisting its record. The three stores are
        // still empty in that window, so the store checks alone would let this create through
        // and both would write the same id.
        assertTrue(provisioningIds.claim("racing-cluster"));

        AwsException ex = assertThrows(AwsException.class,
                () -> service.createCacheCluster(request("racing-cluster")));
        assertEquals("CacheClusterAlreadyExists", ex.getErrorCode());
        verify(containerManager, never()).tryStart(eq("racing-cluster"), anyString(), any());

        // The refusal must not have released the claim the other create still holds.
        assertFalse(provisioningIds.claim("racing-cluster"));

        // Once that create finishes and releases, the id is free again.
        provisioningIds.release("racing-cluster");
        assertEquals("racing-cluster",
                service.createCacheCluster(request("racing-cluster")).getCacheClusterId());
    }

    @Test
    void getUnknownClusterThrows() {
        AwsException ex = assertThrows(AwsException.class, () -> service.getCacheCluster("no-such-cluster"));
        assertEquals("CacheClusterNotFound", ex.getErrorCode());
    }

    @Test
    void listClustersReturnsAll() {
        service.createCacheCluster(request("cluster-a"));
        service.createCacheCluster(request("cluster-b"));

        Collection<CacheCluster> list = service.listCacheClusters(null);
        assertEquals(2, list.size());
    }

    @Test
    void listClustersFiltersById() {
        service.createCacheCluster(request("cluster-a"));
        service.createCacheCluster(request("cluster-b"));

        Collection<CacheCluster> list = service.listCacheClusters("cluster-a");
        assertEquals(1, list.size());
        assertEquals("cluster-a", list.iterator().next().getCacheClusterId());
    }

    @Test
    void deleteClusterRemovesIt() {
        service.createCacheCluster(request("my-cluster"));
        service.deleteCacheCluster("my-cluster");

        AwsException ex = assertThrows(AwsException.class, () -> service.getCacheCluster("my-cluster"));
        assertEquals("CacheClusterNotFound", ex.getErrorCode());
    }

    @Test
    void createClusterUsesContainerHostWhenHostnameNotConfigured() {
        ElastiCacheMemcachedContainerManager containerManager = mock(ElastiCacheMemcachedContainerManager.class);
        StorageFactory storageFactory = mock(StorageFactory.class);
        EmulatorConfig config = mock(EmulatorConfig.class);

        EmulatorConfig.ServicesConfig servicesConfig = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.ElastiCacheServiceConfig ecConfig = mock(EmulatorConfig.ElastiCacheServiceConfig.class);
        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.elasticache()).thenReturn(ecConfig);
        when(ecConfig.defaultMemcachedImage()).thenReturn("memcached:1.6");
        when(config.hostname()).thenReturn(Optional.empty());

        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(inv -> AccountAwareStorageBackend.inMemory("000000000000"));
        when(containerManager.tryStart(anyString(), anyString(), any()))
                .thenReturn(new ElastiCacheContainerHandle("cid", "cluster", "172.20.0.10", 11211));

        ElastiCacheMemcachedService containerModeService =
                new ElastiCacheMemcachedService(containerManager, storageFactory, config,
                        new ElastiCacheProvisioningIds(), REGION_RESOLVER);

        CacheCluster cluster = containerModeService.createCacheCluster(request("container-cluster"));

        assertEquals("172.20.0.10", cluster.getConfigurationEndpoint().address());
    }

    @Test
    void theConfiguredHostnameNamesTheEndpointWhenTheCachePortIsPublishedOnFlocisHost() {
        when(config.hostname()).thenReturn(Optional.of("floci.example"));
        when(containerManager.tryStart(anyString(), anyString(), any()))
                .thenReturn(new ElastiCacheContainerHandle("cid", "cluster", "127.0.0.1", 32770));

        CacheCluster cluster = service.createCacheCluster(request("native-cluster"));

        assertEquals("floci.example", cluster.getConfigurationEndpoint().address());
        assertEquals(32770, cluster.getConfigurationEndpoint().port());
    }

    @Test
    void inDockerTheEndpointIsTheCachesOwnAddressEvenWithAHostnameConfigured() {
        // Floci has no Memcached listener: with Floci in a container the cache port is only exposed on the cache
        // network, so <floci.hostname>:11211 would reach nothing.
        when(config.hostname()).thenReturn(Optional.of("floci"));
        when(containerManager.exposesOnlyToItsNetwork()).thenReturn(true);
        when(containerManager.tryStart(anyString(), anyString(), any()))
                .thenReturn(new ElastiCacheContainerHandle("cid", "cluster", "172.20.0.10", 11211));

        CacheCluster cluster = service.createCacheCluster(request("container-cluster"));

        assertEquals("172.20.0.10", cluster.getConfigurationEndpoint().address());
        assertEquals(11211, cluster.getConfigurationEndpoint().port());
    }

    @Test
    void inDockerAClusterWithoutAContainerStillReportsTheConfiguredHostname() {
        when(config.hostname()).thenReturn(Optional.of("floci"));
        when(containerManager.exposesOnlyToItsNetwork()).thenReturn(true);
        when(containerManager.tryStart(anyString(), anyString(), any())).thenReturn(null);

        CacheCluster cluster = service.createCacheCluster(request("no-docker-cluster"));

        assertEquals("floci", cluster.getConfigurationEndpoint().address());
        assertEquals(11211, cluster.getConfigurationEndpoint().port());
    }

    @Test
    void inDockerARestoredClusterIsRepointedAtTheCachesOwnAddress() {
        // serviceWith configures floci.hostname, which the endpoint does not take in Docker.
        StorageFactory storageFactory = sharedStorageFactory();
        ElastiCacheMemcachedContainerManager beforeRestart = mock(ElastiCacheMemcachedContainerManager.class);
        when(beforeRestart.exposesOnlyToItsNetwork()).thenReturn(true);
        when(beforeRestart.tryStart(anyString(), anyString(), any()))
                .thenReturn(new ElastiCacheContainerHandle("cid", "my-cluster", "172.20.0.10", 11211));
        serviceWith(storageFactory, beforeRestart).createCacheCluster(request("my-cluster"));

        ElastiCacheMemcachedContainerManager restarted = mock(ElastiCacheMemcachedContainerManager.class);
        when(restarted.exposesOnlyToItsNetwork()).thenReturn(true);
        when(restarted.tryStart(anyString(), anyString(), any()))
                .thenReturn(new ElastiCacheContainerHandle("cid2", "my-cluster", "172.20.0.11", 11211));
        ElastiCacheMemcachedService restartedService = serviceWith(storageFactory, restarted);

        restartedService.restorePersistedRuntime().join();

        assertEquals("172.20.0.11", restartedService.getCacheCluster("my-cluster").getConfigurationEndpoint().address());
    }

    @Test
    void createClusterWithoutDockerDaemonStillReachesAvailable() {
        // tryStart() returns null when no Docker daemon is reachable. The cache cluster record is
        // metadata, so the create still succeeds and the cluster reaches 'available' on the first
        // describe (what SDK/Terraform waiters poll), on Memcached's well-known port.
        when(containerManager.tryStart(anyString(), anyString(), any())).thenReturn(null);

        CacheCluster cluster = service.createCacheCluster(request("no-docker-cluster"));

        assertEquals(CacheClusterStatus.AVAILABLE, cluster.getCacheClusterStatus());
        assertEquals("localhost", cluster.getConfigurationEndpoint().address());
        assertEquals(11211, cluster.getConfigurationEndpoint().port());
        assertEquals("no-docker-cluster",
                service.getCacheCluster("no-docker-cluster").getCacheClusterId());

        // Delete must not reach for a container that was never created.
        service.deleteCacheCluster("no-docker-cluster");
        verify(containerManager, never()).stop(any());
    }

    @Test
    void restorePersistedRuntimeRestartsTheContainerInTheClustersRegion() {
        StorageFactory storageFactory = sharedStorageFactory();
        ElastiCacheMemcachedContainerManager beforeRestart = mock(ElastiCacheMemcachedContainerManager.class);
        when(beforeRestart.tryStart(anyString(), anyString(), any()))
                .thenReturn(new ElastiCacheContainerHandle("cid", "eu-cluster", "localhost", 32770));
        serviceWith(storageFactory, beforeRestart).createCacheCluster(request("eu-cluster", "eu-west-1"));
        verify(beforeRestart).tryStart(eq("eu-cluster"), anyString(), eq("eu-west-1"));

        ElastiCacheMemcachedContainerManager restarted = mock(ElastiCacheMemcachedContainerManager.class);
        when(restarted.tryStart(anyString(), anyString(), any()))
                .thenReturn(new ElastiCacheContainerHandle("cid2", "eu-cluster", "localhost", 32771));
        serviceWith(storageFactory, restarted).restorePersistedRuntime().join();

        verify(restarted).tryStart(eq("eu-cluster"), anyString(), eq("eu-west-1"));
    }

    @Test
    void restorePersistedRuntimeRestartsTheContainerAndRepointsTheEndpoint() {
        StorageFactory storageFactory = sharedStorageFactory();
        ElastiCacheMemcachedContainerManager beforeRestart = mock(ElastiCacheMemcachedContainerManager.class);
        when(beforeRestart.tryStart(anyString(), anyString(), any()))
                .thenReturn(new ElastiCacheContainerHandle("cid", "my-cluster", "localhost", 32770));
        serviceWith(storageFactory, beforeRestart).createCacheCluster(request("my-cluster"));

        ElastiCacheMemcachedContainerManager restarted = mock(ElastiCacheMemcachedContainerManager.class);
        when(restarted.tryStart(anyString(), anyString(), any()))
                .thenReturn(new ElastiCacheContainerHandle("cid2", "my-cluster", "localhost", 32771));
        ElastiCacheMemcachedService restartedService = serviceWith(storageFactory, restarted);

        restartedService.restorePersistedRuntime().join();

        verify(restarted).tryStart(eq("my-cluster"), anyString(), any());
        CacheCluster cluster = restartedService.getCacheCluster("my-cluster");
        assertEquals(CacheClusterStatus.AVAILABLE, cluster.getCacheClusterStatus());
        assertEquals(32771, cluster.getConfigurationEndpoint().port(),
                "Docker publishes a fresh host port per run, so the endpoint must follow it");
    }

    @Test
    void memcachedRestoreFailureReportsRestoreFailed() {
        StorageFactory storageFactory = sharedStorageFactory();
        ElastiCacheMemcachedContainerManager beforeRestart = mock(ElastiCacheMemcachedContainerManager.class);
        when(beforeRestart.tryStart(anyString(), anyString(), any()))
                .thenReturn(new ElastiCacheContainerHandle("cid", "my-cluster", "localhost", 11211));
        serviceWith(storageFactory, beforeRestart).createCacheCluster(request("my-cluster"));

        ElastiCacheMemcachedContainerManager restarted = mock(ElastiCacheMemcachedContainerManager.class);
        when(restarted.tryStart(anyString(), anyString(), any()))
                .thenThrow(new RuntimeException("container failed"));
        ElastiCacheMemcachedService restartedService = serviceWith(storageFactory, restarted);

        restartedService.restorePersistedRuntime().join();

        CacheCluster cluster = restartedService.getCacheCluster("my-cluster");
        assertEquals(CacheClusterStatus.RESTORE_FAILED, cluster.getCacheClusterStatus());
        assertNull(cluster.getConfigurationEndpoint(),
                "A cluster whose container is gone must not advertise an endpoint");
    }

    @Test
    void restoreDoesNotResurrectAClusterDeletedWhileItWasRestoring() {
        StorageFactory storageFactory = sharedStorageFactory();
        ElastiCacheMemcachedContainerManager beforeRestart = mock(ElastiCacheMemcachedContainerManager.class);
        when(beforeRestart.tryStart(anyString(), anyString(), any()))
                .thenReturn(new ElastiCacheContainerHandle("cid", "my-cluster", "localhost", 32770));
        serviceWith(storageFactory, beforeRestart).createCacheCluster(request("my-cluster"));

        ElastiCacheMemcachedContainerManager restarted = mock(ElastiCacheMemcachedContainerManager.class);
        ElastiCacheMemcachedService restartedService = serviceWith(storageFactory, restarted);
        ElastiCacheContainerHandle restoredHandle =
                new ElastiCacheContainerHandle("cid2", "my-cluster", "localhost", 32771);
        // The delete lands in the window the cluster's monitor closes: the container is up, the
        // record has not been written back yet.
        when(restarted.tryStart(anyString(), anyString(), any())).thenAnswer(inv -> {
            restartedService.deleteCacheCluster("my-cluster");
            return restoredHandle;
        });

        restartedService.restorePersistedRuntime().join();

        assertThrows(AwsException.class, () -> restartedService.getCacheCluster("my-cluster"),
                "A cluster deleted while it was restoring must stay deleted");
        verify(restarted).stop(restoredHandle);
    }

    private static StorageFactory sharedStorageFactory() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        Map<String, Object> backends = new ConcurrentHashMap<>();
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(inv ->
                backends.computeIfAbsent(inv.getArgument(1, String.class),
                        key -> AccountAwareStorageBackend.inMemory("000000000000")));
        return storageFactory;
    }

    private static ElastiCacheMemcachedService serviceWith(StorageFactory storageFactory,
                                                           ElastiCacheMemcachedContainerManager containerManager) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig servicesConfig = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.ElastiCacheServiceConfig ecConfig = mock(EmulatorConfig.ElastiCacheServiceConfig.class);
        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.elasticache()).thenReturn(ecConfig);
        when(ecConfig.defaultMemcachedImage()).thenReturn("memcached:1.6");
        when(config.hostname()).thenReturn(Optional.of("localhost"));
        return new ElastiCacheMemcachedService(containerManager, storageFactory, config,
                new ElastiCacheProvisioningIds(), REGION_RESOLVER);
    }

    /** A CreateCacheCluster for a Memcached cluster that sets the topic and the placement of its nodes. */
    private static ElastiCacheService.CreateCacheClusterRequest placed(String clusterId, int nodes, String topicArn,
                                                                       String azMode, List<String> zones) {
        return new ElastiCacheService.CreateCacheClusterRequest(clusterId, "memcached", null, null,
                nodes, null, null, null, null, null, null, null, null, null, null, null, null, null,
                "us-east-1", null, null, null, topicArn, null, azMode, zones);
    }

    /** A CreateCacheCluster for a Memcached cluster that sets nothing but its id. */
    static ElastiCacheService.CreateCacheClusterRequest request(String clusterId) {
        return request(clusterId, "us-east-1");
    }

    static ElastiCacheService.CreateCacheClusterRequest request(String clusterId, String region) {
        return new ElastiCacheService.CreateCacheClusterRequest(clusterId, "memcached", null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                region, null);
    }

    @Test
    void deleteUnknownClusterIncludesClusterIdInErrorMessage() {
        AwsException ex = assertThrows(AwsException.class, () -> service.deleteCacheCluster("missing-cluster"));
        assertEquals("CacheClusterNotFound", ex.getErrorCode());
        assertEquals("Cache cluster missing-cluster not found.", ex.getMessage());
    }

    @Test
    void provisioningFailureRollsBackContainerAndStorage() {
        StorageFactory failingStorageFactory = mock(StorageFactory.class);
        AccountAwareStorageBackend<CacheCluster> store = spy(AccountAwareStorageBackend.inMemory("000000000000"));
        doThrow(new RuntimeException("Storage failure")).when(store).put(anyString(), any());
        when(failingStorageFactory.create(anyString(), anyString(), any())).thenAnswer(inv -> store);

        ElastiCacheMemcachedService failingService = new ElastiCacheMemcachedService(
                containerManager, failingStorageFactory, config, provisioningIds, REGION_RESOLVER);

        assertThrows(RuntimeException.class, () -> failingService.createCacheCluster(request("fail-cluster")));

        verify(containerManager).stop(any(ElastiCacheContainerHandle.class));
        assertTrue(store.get("fail-cluster").isEmpty());
    }
}
