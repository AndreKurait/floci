package io.floci.aws.services.elasticache;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerManager;
import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.elasticache.model.CacheCluster;
import io.floci.aws.services.elasticache.model.CacheClusterStatus;
import io.floci.aws.services.elasticache.model.ElastiCacheSnapshot;
import io.floci.aws.services.elasticache.proxy.ElastiCacheProxyManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Snapshots of a cluster-mode-disabled replication group or a standalone cache cluster, with the container layer mocked: what a
 * snapshot reads from its group's backend is what a group created from it loads, and the failure
 * paths leave neither a snapshot nor a group behind.
 */
class ElastiCacheSnapshotServiceTest {

    private static final String RDB = "UkVESVMwMDEx+gl2YWxrZXktdmVyBTguMC4x/w==";

    private ElastiCacheService service;
    private ElastiCacheContainerManager containerManager;
    private ElastiCacheProxyManager proxyManager;
    private SnapshotSeedFiles seedFiles;
    private Map<String, AccountAwareStorageBackend<?>> backendsByFile;

    @BeforeEach
    void setUp() {
        ElastiCacheServiceFixture fixture = new ElastiCacheServiceFixture();
        service = fixture.service;
        containerManager = fixture.containerManager;
        proxyManager = fixture.proxyManager;
        backendsByFile = fixture.backendsByFile;
        seedFiles = mock(SnapshotSeedFiles.class);
        service.seedFiles = seedFiles;
        // Every group gets a container named after it, except "headless", which gets none.
        doAnswer(inv -> "headless".equals(inv.getArgument(0)) ? null
                : ElastiCacheServiceFixture.containerHandle(inv.getArgument(0)))
                .when(containerManager).tryStart(anyString(), anyString(), any());
        doAnswer(inv -> "headless".equals(inv.getArgument(0)) ? null
                : ElastiCacheServiceFixture.containerHandle(inv.getArgument(0)))
                .when(containerManager).tryStart(anyString(), anyString(), anyString(), any());
        when(containerManager.snapshot(eq("container-source"), any())).thenReturn(RDB);
    }

    @Test
    void theSnapshotsRdbSeedsAGroupCreatedFromIt() {
        group("source");

        ElastiCacheSnapshot snapshot = service.createSnapshot("snap", "source", null);
        service.createReplicationGroupFromSnapshot(request("restored", null), "snap");

        assertEquals("available", snapshot.getSnapshotStatus());
        assertEquals("manual", snapshot.getSnapshotSource());
        assertEquals("source", snapshot.getReplicationGroupId());
        assertEquals("arn:aws:elasticache:us-east-1:000000000000:snapshot:snap", snapshot.getArn());
        verify(containerManager).tryStart("restored", "valkey/valkey:8", "us-east-1", RDB);
        assertEquals("restored", service.getReplicationGroup("restored").getReplicationGroupId());
    }

    @Test
    void theSnapshotSignsInAsTheBackendsAdministratorOnceTheProxyTurnedTheDefaultUserOff() {
        group("source");
        List<String> administrator = List.of("floci-admin-example", "example-password");
        when(proxyManager.backendAdministrator("source")).thenReturn(administrator);

        service.createSnapshot("snap", "source", null);

        verify(containerManager).snapshot("container-source", administrator);
    }

    @Test
    void aGroupWithoutASnapshotStartsWithoutOne() {
        group("plain");

        verify(containerManager).tryStart("plain", "valkey/valkey:8", "us-east-1");
        verify(containerManager, never()).tryStart(eq("plain"), anyString(), anyString(), any());
    }

    @Test
    void theRdbIsLoadedBeforeTheGroupIsPublishedOrReachable() {
        group("source");
        service.createSnapshot("snap", "source", null);
        AtomicReference<String> duringLoad = new AtomicReference<>();
        doAnswer(inv -> {
            duringLoad.set(fault(() -> service.getReplicationGroup("restored")));
            return ElastiCacheServiceFixture.containerHandle("restored");
        }).when(containerManager).tryStart("restored", "valkey/valkey:8", "us-east-1", RDB);

        service.createReplicationGroupFromSnapshot(request("restored", null), "snap");

        assertEquals("ReplicationGroupNotFoundFault", duringLoad.get());
        InOrder order = inOrder(containerManager, proxyManager);
        order.verify(containerManager).tryStart("restored", "valkey/valkey:8", "us-east-1", RDB);
        order.verify(proxyManager).startProxy(eq("restored"), any(), anyInt(), anyString(), anyInt(), any());
    }

    @Test
    void aCacheClusterIdNamesTheGroupItBelongsTo() {
        group("source");
        String member = service.memberCacheClusters(service.getReplicationGroup("source")).getFirst().cacheClusterId();

        ElastiCacheSnapshot snapshot = service.createSnapshot("snap", null, member);

        assertEquals("source", snapshot.getReplicationGroupId());
        assertEquals(member, snapshot.getCacheClusterId());
        assertEquals("CacheClusterNotFound", fault(() -> service.createSnapshot("other", null, "no-such-cluster")));
    }

    @Test
    void aCacheClusterNamedWithAGroupMustBeOneOfItsMembers() {
        group("source");
        group("another");
        String member = service.memberCacheClusters(service.getReplicationGroup("source")).getFirst().cacheClusterId();
        String stranger = service.memberCacheClusters(service.getReplicationGroup("another")).getFirst().cacheClusterId();

        assertEquals("InvalidParameterCombination", fault(() -> service.createSnapshot("snap", "source", stranger)));
        assertEquals(member, service.createSnapshot("snap", "source", member).getCacheClusterId());
    }

    @Test
    void theGroupCannotBeDeletedWhileItsRdbIsRead() throws Exception {
        group("source");
        AtomicReference<Thread> deleter = new AtomicReference<>();
        AtomicReference<Throwable> deleteFailure = new AtomicReference<>();
        when(containerManager.snapshot(eq("container-source"), any())).thenAnswer(inv -> {
            Thread thread = new Thread(() -> {
                try {
                    service.deleteReplicationGroup("source");
                } catch (Throwable t) {
                    deleteFailure.set(t);
                }
            });
            deleter.set(thread);
            thread.start();
            awaitBlockedOrDone(thread);
            assertTrue(thread.isAlive(), "the delete ran while the RDB was being read");
            return RDB;
        });

        assertEquals("available", service.createSnapshot("snap", "source", null).getSnapshotStatus());
        deleter.get().join(10_000);

        assertNull(deleteFailure.get());
        assertEquals("ReplicationGroupNotFoundFault", fault(() -> service.getReplicationGroup("source")));
    }

    @Test
    void aTakenNameIsRefused() {
        group("source");
        service.createSnapshot("snap", "source", null);

        assertEquals("SnapshotAlreadyExistsFault", fault(() -> service.createSnapshot("snap", "source", null)));
    }

    @Test
    void aGroupWithoutARunningBackendCannotBeSnapshotted() {
        group("headless");

        assertEquals("InvalidReplicationGroupState", fault(() -> service.createSnapshot("snap", "headless", null)));
        assertTrue(service.describeSnapshots(null, null, null, null).isEmpty());
    }

    @Test
    void aBackendThatCannotBeReadLeavesNoSnapshot() {
        group("source");
        when(containerManager.snapshot(eq("container-source"), any())).thenThrow(new IllegalStateException("SAVE exited 1"));

        assertEquals("InvalidReplicationGroupState", fault(() -> service.createSnapshot("snap", "source", null)));
        assertEquals("SnapshotNotFoundFault", fault(() -> service.getSnapshot("snap")));
    }

    @Test
    void aSnapshotWhoseArchiveIsLostIsRefusedBeforeAnyGroupExists() {
        group("source");
        service.createSnapshot("snap", "source", null);
        backendsByFile.get("elasticache-snapshot-data.json").clear();

        assertEquals("InvalidSnapshotState",
                fault(() -> service.createReplicationGroupFromSnapshot(request("restored", null), "snap")));
        assertEquals("ReplicationGroupNotFoundFault", fault(() -> service.getReplicationGroup("restored")));
        verify(containerManager, never()).tryStart(eq("restored"), anyString(), any());
        verify(containerManager, never()).tryStart(eq("restored"), anyString(), anyString(), any());
    }

    @Test
    void aGroupTheRdbCannotBeLoadedIntoIsRemovedAndTheRestIsKept() {
        group("source");
        service.createSnapshot("snap", "source", null);
        doThrow(new ElastiCacheContainerManager.SnapshotRestoreException("the server could not load it"))
                .when(containerManager).tryStart("restored", "valkey/valkey:8", "us-east-1", RDB);

        assertEquals("InvalidSnapshotState",
                fault(() -> service.createReplicationGroupFromSnapshot(request("restored", null), "snap")));
        assertEquals("ReplicationGroupNotFoundFault", fault(() -> service.getReplicationGroup("restored")));
        verify(proxyManager, never()).startProxy(eq("restored"), any(), anyInt(), anyString(), anyInt(), any());
        // The container of the failed start is removed by id, since no handle came back.
        verify(containerManager).stopByGroupId("restored");
        // Neither the group the snapshot came from nor the snapshot is lost.
        assertEquals("source", service.getReplicationGroup("source").getReplicationGroupId());
        assertEquals("available", service.getSnapshot("snap").getSnapshotStatus());
        // The failed group's name and port are free again.
        service.createReplicationGroupFromSnapshot(request("restored-again", null), "snap");
    }

    @Test
    void withoutADockerDaemonASnapshotCannotBeRestoredAndNothingIsLeftBehind() {
        group("source");
        service.createSnapshot("snap", "source", null);

        assertEquals("InvalidReplicationGroupState",
                fault(() -> service.createReplicationGroupFromSnapshot(request("headless", null), "snap")));
        assertEquals("ReplicationGroupNotFoundFault", fault(() -> service.getReplicationGroup("headless")));
        verify(containerManager).stopByGroupId("headless");
    }

    @Test
    void aClusterModeGroupCannotBeSeededAndIsNeverStarted() {
        group("source");
        service.createSnapshot("snap", "source", null);

        assertEquals("InvalidParameterCombination",
                fault(() -> service.createReplicationGroupFromSnapshot(request("sharded", "enabled"), "snap")));
        verify(containerManager, never()).tryStart(eq("sharded"), anyString(), any());
        verify(containerManager, never()).tryStart(eq("sharded"), anyString(), anyString(), any());
    }

    @Test
    void theRdbFileOfAnS3ArnSeedsAGroupCreatedFromIt() {
        byte[] file = "REDIS0011 example".getBytes(StandardCharsets.UTF_8);
        when(seedFiles.read("seeds", "dumps/data.rdb", "us-east-1")).thenReturn(file);

        service.createReplicationGroupFromSnapshotArns(request("restored", null),
                List.of("arn:aws:s3:::seeds/dumps/data.rdb"));

        verify(containerManager).tryStart("restored", "valkey/valkey:8", "us-east-1",
                Base64.getEncoder().encodeToString(file));
        assertEquals("restored", service.getReplicationGroup("restored").getReplicationGroupId());
    }

    @Test
    void anS3ArnThatNamesNothingIsRefusedBeforeAnyGroupExists() {
        when(seedFiles.read("seeds", "gone.rdb", "us-east-1"))
                .thenThrow(new AwsException("NoSuchKey", "The specified key does not exist.", 404));
        when(seedFiles.read("no-bucket", "data.rdb", "us-east-1"))
                .thenThrow(new AwsException("NoSuchBucket", "The specified bucket does not exist.", 404));

        assertEquals("InvalidARN", fault(() -> service.createReplicationGroupFromSnapshotArns(
                request("restored", null), List.of("arn:aws:s3:::seeds/gone.rdb"))));
        assertEquals("InvalidARN", fault(() -> service.createReplicationGroupFromSnapshotArns(
                request("restored", null), List.of("arn:aws:s3:::no-bucket/data.rdb"))));
        assertEquals("ReplicationGroupNotFoundFault", fault(() -> service.getReplicationGroup("restored")));
        verify(containerManager, never()).tryStart(eq("restored"), anyString(), any());
        verify(containerManager, never()).tryStart(eq("restored"), anyString(), anyString(), any());
    }

    @Test
    void aSnapshotArnThatIsNotAnS3ObjectArnIsRefused() {
        for (String arn : List.of("not-an-arn", "arn:aws:s3:::seeds", "arn:aws:sns:us-east-1:000000000000:topic",
                "arn:aws:s3:::seeds/a,b.rdb")) {
            assertEquals("InvalidARN", fault(() -> service.createReplicationGroupFromSnapshotArns(
                    request("restored", null), List.of(arn))), arn);
        }
        verify(seedFiles, never()).read(anyString(), anyString(), anyString());
    }

    @Test
    void anEmptyRdbFileIsRefusedBeforeAnyGroupExists() {
        when(seedFiles.read("seeds", "empty.rdb", "us-east-1")).thenReturn(new byte[0]);

        assertEquals("InvalidSnapshotState", fault(() -> service.createReplicationGroupFromSnapshotArns(
                request("restored", null), List.of("arn:aws:s3:::seeds/empty.rdb"))));
        assertEquals("ReplicationGroupNotFoundFault", fault(() -> service.getReplicationGroup("restored")));
    }

    @Test
    void moreThanOneRdbFileOrAClusterModeGroupCannotBeSeededFromArns() {
        assertEquals("InvalidParameterValue", fault(() -> service.createReplicationGroupFromSnapshotArns(
                request("two", null), List.of("arn:aws:s3:::seeds/a.rdb", "arn:aws:s3:::seeds/b.rdb"))));
        assertEquals("InvalidParameterCombination", fault(() -> service.createReplicationGroupFromSnapshotArns(
                request("sharded", "enabled"), List.of("arn:aws:s3:::seeds/a.rdb"))));
        verify(seedFiles, never()).read(anyString(), anyString(), anyString());
        verify(containerManager, never()).tryStart(eq("sharded"), anyString(), anyString(), any());
    }

    @Test
    void anRdbFileTheServerCannotLoadRemovesTheGroup() {
        byte[] file = "not an rdb".getBytes(StandardCharsets.UTF_8);
        when(seedFiles.read("seeds", "bad.rdb", "us-east-1")).thenReturn(file);
        doThrow(new ElastiCacheContainerManager.SnapshotRestoreException("the server could not load it"))
                .when(containerManager).tryStart("restored", "valkey/valkey:8", "us-east-1",
                        Base64.getEncoder().encodeToString(file));

        assertEquals("InvalidSnapshotState", fault(() -> service.createReplicationGroupFromSnapshotArns(
                request("restored", null), List.of("arn:aws:s3:::seeds/bad.rdb"))));
        assertEquals("ReplicationGroupNotFoundFault", fault(() -> service.getReplicationGroup("restored")));
        verify(proxyManager, never()).startProxy(eq("restored"), any(), anyInt(), anyString(), anyInt(), any());
        verify(containerManager).stopByGroupId("restored");
    }

    @Test
    void theSnapshotsRdbSeedsACacheClusterCreatedFromIt() {
        group("source");
        service.createSnapshot("snap", "source", null);

        CacheCluster cluster = service.createCacheCluster(clusterRequest("restored", "snap", null));

        assertEquals(CacheClusterStatus.AVAILABLE, cluster.getCacheClusterStatus());
        verify(containerManager).tryStart("restored", "valkey/valkey:8", "us-east-1", RDB);
        assertEquals("restored", service.findCacheClusters("restored").getFirst().getCacheClusterId());
    }

    @Test
    void aStandaloneClustersRdbIsItsSnapshotAndSeedsAnother() {
        service.createCacheCluster(clusterRequest("source", null, null));

        ElastiCacheSnapshot snapshot = service.createSnapshot("snap", null, "source");
        service.createCacheCluster(clusterRequest("restored", "snap", null));

        assertEquals("source", snapshot.getCacheClusterId());
        assertNull(snapshot.getReplicationGroupId());
        assertEquals("available", snapshot.getSnapshotStatus());
        assertEquals("arn:aws:elasticache:us-east-1:000000000000:snapshot:snap", snapshot.getArn());
        assertEquals(List.of(snapshot), service.describeSnapshots(null, null, "source", null));
        verify(containerManager).tryStart("restored", "valkey/valkey:8", "us-east-1", RDB);
    }

    @Test
    void aStandaloneClusterWithoutARunningBackendCannotBeSnapshotted() {
        service.createCacheCluster(clusterRequest("headless", null, null));

        assertEquals("InvalidCacheClusterState", fault(() -> service.createSnapshot("snap", null, "headless")));
        assertTrue(service.describeSnapshots(null, null, null, null).isEmpty());
    }

    @Test
    void aCacheClusterWithoutASnapshotStartsWithoutOne() {
        service.createCacheCluster(clusterRequest("plain", null, null));

        verify(containerManager).tryStart("plain", "valkey/valkey:8", "us-east-1");
        verify(containerManager, never()).tryStart(eq("plain"), anyString(), anyString(), any());
    }

    @Test
    void theRdbIsLoadedBeforeTheCacheClusterIsPublishedOrReachable() {
        group("source");
        service.createSnapshot("snap", "source", null);
        AtomicReference<Integer> duringLoad = new AtomicReference<>();
        doAnswer(inv -> {
            duringLoad.set(service.findCacheClusters("restored").size());
            return ElastiCacheServiceFixture.containerHandle("restored");
        }).when(containerManager).tryStart("restored", "valkey/valkey:8", "us-east-1", RDB);

        service.createCacheCluster(clusterRequest("restored", "snap", null));

        assertEquals(0, duringLoad.get());
        InOrder order = inOrder(containerManager, proxyManager);
        order.verify(containerManager).tryStart("restored", "valkey/valkey:8", "us-east-1", RDB);
        order.verify(proxyManager).startProxy(eq("restored"), any(), anyInt(), anyString(), anyInt(), any());
    }

    @Test
    void aSnapshotThatDoesNotExistOrWhoseArchiveIsLostRefusesTheCacheClusterBeforeAnythingStarts() {
        group("source");
        service.createSnapshot("snap", "source", null);

        assertEquals("SnapshotNotFoundFault", fault(() -> service.createCacheCluster(
                clusterRequest("restored", "missing", null))));
        backendsByFile.get("elasticache-snapshot-data.json").clear();
        assertEquals("InvalidSnapshotState", fault(() -> service.createCacheCluster(
                clusterRequest("restored", "snap", null))));

        assertTrue(service.findCacheClusters("restored").isEmpty());
        verify(containerManager, never()).tryStart(eq("restored"), anyString(), any());
        verify(containerManager, never()).tryStart(eq("restored"), anyString(), anyString(), any());
    }

    @Test
    void theRdbFileOfAnS3ArnSeedsACacheClusterCreatedFromIt() {
        byte[] file = "REDIS0011 example".getBytes(StandardCharsets.UTF_8);
        when(seedFiles.read("seeds", "dumps/data.rdb", "us-east-1")).thenReturn(file);

        service.createCacheCluster(clusterRequest("restored", null, List.of("arn:aws:s3:::seeds/dumps/data.rdb")));

        verify(containerManager).tryStart("restored", "valkey/valkey:8", "us-east-1",
                Base64.getEncoder().encodeToString(file));
        assertEquals("restored", service.findCacheClusters("restored").getFirst().getCacheClusterId());
    }

    @Test
    void aSnapshotNameWinsOverSnapshotArnsOnACacheCluster() {
        group("source");
        service.createSnapshot("snap", "source", null);

        service.createCacheCluster(clusterRequest("restored", "snap", List.of("arn:aws:s3:::seeds/a.rdb")));

        verify(containerManager).tryStart("restored", "valkey/valkey:8", "us-east-1", RDB);
        verify(seedFiles, never()).read(anyString(), anyString(), anyString());
    }

    @Test
    void anS3ArnThatIsUnusableOrOneOfSeveralIsRefusedForACacheClusterBeforeAnythingStarts() {
        when(seedFiles.read("seeds", "gone.rdb", "us-east-1"))
                .thenThrow(new AwsException("NoSuchKey", "The specified key does not exist.", 404));
        when(seedFiles.read("seeds", "empty.rdb", "us-east-1")).thenReturn(new byte[0]);

        assertEquals("InvalidARN", fault(() -> service.createCacheCluster(
                clusterRequest("restored", null, List.of("arn:aws:s3:::seeds/gone.rdb")))));
        assertEquals("InvalidARN", fault(() -> service.createCacheCluster(
                clusterRequest("restored", null, List.of("not-an-arn")))));
        assertEquals("InvalidSnapshotState", fault(() -> service.createCacheCluster(
                clusterRequest("restored", null, List.of("arn:aws:s3:::seeds/empty.rdb")))));
        assertEquals("InvalidParameterValue", fault(() -> service.createCacheCluster(clusterRequest("restored", null,
                List.of("arn:aws:s3:::seeds/a.rdb", "arn:aws:s3:::seeds/b.rdb")))));

        assertTrue(service.findCacheClusters("restored").isEmpty());
        verify(containerManager, never()).tryStart(eq("restored"), anyString(), any());
        verify(containerManager, never()).tryStart(eq("restored"), anyString(), anyString(), any());
    }

    @Test
    void aCacheClusterTheRdbCannotBeLoadedIntoIsRemovedAndItsPortIsFreeAgain() {
        group("source");
        service.createSnapshot("snap", "source", null);
        doThrow(new ElastiCacheContainerManager.SnapshotRestoreException("the server could not load it"))
                .when(containerManager).tryStart("restored", "valkey/valkey:8", "us-east-1", RDB);

        assertEquals("InvalidSnapshotState", fault(() -> service.createCacheCluster(
                clusterRequest("restored", "snap", null))));

        assertTrue(service.findCacheClusters("restored").isEmpty());
        verify(proxyManager, never()).startProxy(eq("restored"), any(), anyInt(), anyString(), anyInt(), any());
        verify(containerManager).stopByGroupId("restored");
        assertEquals("available", service.getSnapshot("snap").getSnapshotStatus());
        service.createCacheCluster(clusterRequest("restored-again", "snap", null));
    }

    @Test
    void withoutADockerDaemonASnapshotCannotBeRestoredIntoACacheClusterAndNothingIsLeftBehind() {
        group("source");
        service.createSnapshot("snap", "source", null);

        assertEquals("InvalidCacheClusterState", fault(() -> service.createCacheCluster(
                clusterRequest("headless", "snap", null))));

        assertTrue(service.findCacheClusters("headless").isEmpty());
        verify(containerManager).stopByGroupId("headless");
    }

    @Test
    void describeMatchesEveryFilterAndDeleteRemovesTheSnapshot() {
        group("source");
        service.createSnapshot("snap", "source", null);

        assertEquals(1, service.describeSnapshots("snap", "source", null, "manual").size());
        assertTrue(service.describeSnapshots("snap", "another-group", null, null).isEmpty());
        assertTrue(service.describeSnapshots(null, null, null, "automated").isEmpty());

        assertEquals("deleting", service.deleteSnapshot("snap").getSnapshotStatus());
        assertEquals("SnapshotNotFoundFault", fault(() -> service.describeSnapshots("snap", null, null, null)));
        assertEquals("SnapshotNotFoundFault", fault(() -> service.deleteSnapshot("snap")));
        assertEquals("InvalidParameterValue", fault(() -> service.deleteSnapshot(null)));
        assertEquals("SnapshotNotFoundFault",
                fault(() -> service.createReplicationGroupFromSnapshot(request("restored", null), "snap")));
    }

    @Test
    void tagsGivenAtCreateAreKeptAndCanBeChanged() {
        group("source");
        String arn = service.createSnapshot("snap", "source", null, Map.of("team", "cache")).getArn();

        assertEquals(Map.of("team", "cache"), service.getSnapshot("snap").getTags());
        assertEquals(Map.of("team", "cache", "env", "test"),
                service.addTagsToResource(arn, Map.of("env", "test"), "us-east-1"));
        assertEquals(Map.of("env", "test"), service.removeTagsFromResource(arn, List.of("team"), "us-east-1"));
        assertEquals(Map.of("env", "test"), service.getSnapshot("snap").getTags());
    }

    @Test
    void describeSnapshotsPagesByNameWithMaxRecordsAndMarker() {
        group("source");
        for (int i = 0; i < 25; i++) {
            service.createSnapshot(String.format("snap-%02d", i), "source", null);
        }

        PaginatedResult<ElastiCacheSnapshot> first = service.describeSnapshots(null, null, null, null, 20, null);
        PaginatedResult<ElastiCacheSnapshot> second =
                service.describeSnapshots(null, null, null, null, 20, first.nextToken());

        assertEquals(20, first.items().size());
        assertEquals("snap-00", first.items().getFirst().getSnapshotName());
        assertEquals(List.of("snap-20", "snap-21", "snap-22", "snap-23", "snap-24"),
                second.items().stream().map(ElastiCacheSnapshot::getSnapshotName).toList());
        assertNull(second.nextToken());
        assertEquals(25, service.describeSnapshots(null, null, null, null, null, null).items().size());
        assertEquals("InvalidParameterValue", fault(() -> service.describeSnapshots(null, null, null, null, 19, null)));
        assertEquals("InvalidParameterValue", fault(() -> service.describeSnapshots(null, null, null, null, 51, null)));
        assertEquals("InvalidParameterValue",
                fault(() -> service.describeSnapshots(null, null, null, null, null, "not-a-marker")));
    }

    /** A delete that asks for a final snapshot takes it before anything of the cache changes. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDeleteTakesItsFinalSnapshotFirstAndOnce(boolean standalone) {
        if (standalone) {
            service.createCacheCluster(clusterRequest("source", null, null));
        } else {
            group("source");
        }
        Runnable delete = () -> {
            if (standalone) {
                service.deleteCacheCluster("source", "last");
            } else {
                service.deleteReplicationGroup("source", "last");
            }
        };
        when(containerManager.snapshot(eq("container-source"), any()))
                .thenThrow(new IllegalStateException("SAVE exited 1")).thenReturn(RDB);

        assertEquals(standalone ? "InvalidCacheClusterState" : "InvalidReplicationGroupState", fault(delete));

        verify(containerManager, never()).stop(any());
        assertEquals("available", standalone
                ? service.findCacheClusters("source").getFirst().getCacheClusterStatus().wireName()
                : service.getReplicationGroup("source").getStatus().wireName());

        IllegalStateException failure = new IllegalStateException("the container cannot be stopped");
        doThrow(failure).doNothing().when(containerManager).stop(any());
        assertSame(failure, assertThrows(IllegalStateException.class, delete::run));
        assertEquals("available", service.getSnapshot("last").getSnapshotStatus());

        delete.run();

        verify(containerManager, times(2)).snapshot(eq("container-source"), any());
        assertEquals(List.of("last"), service.describeSnapshots(null, null, null, null).stream()
                .map(ElastiCacheSnapshot::getSnapshotName).toList());
        assertEquals(standalone ? "CacheClusterNotFound" : "ReplicationGroupNotFoundFault",
                fault(() -> {
                    if (standalone) {
                        service.deleteCacheCluster("source");
                    } else {
                        service.getReplicationGroup("source");
                    }
                }));
    }

    @Test
    void anOlderSnapshotIsNotTakenForTheFinalOne() {
        group("source");
        service.createSnapshot("older", "source", null);
        doThrow(new IllegalStateException("the container cannot be stopped")).when(containerManager).stop(any());
        assertThrows(IllegalStateException.class, () -> service.deleteReplicationGroup("source"));

        assertEquals("SnapshotAlreadyExistsFault", fault(() -> service.deleteReplicationGroup("source", "older")));
    }

    /** The final snapshot of a failed delete is gone, and its name is that of another cache's by now. */
    @Test
    void aSnapshotOfAnotherCacheIsNotTakenForTheFinalOne() {
        group("source");
        group("other");
        when(containerManager.snapshot(eq("container-other"), any())).thenReturn(RDB);
        doThrow(new IllegalStateException("the container cannot be stopped")).when(containerManager).stop(any());
        assertThrows(IllegalStateException.class, () -> service.deleteReplicationGroup("source", "last"));
        service.deleteSnapshot("last");
        service.createSnapshot("last", "other", null);

        assertEquals("SnapshotAlreadyExistsFault", fault(() -> service.deleteReplicationGroup("source", "last")));
    }

    @Test
    void aFinalSnapshotThatCannotBeTakenKeepsTheCache() {
        group("source");
        service.createSnapshot("taken", "source", null);
        when(containerManager.start(anyString(), anyString(), any(), any())).thenAnswer(inv ->
                ElastiCacheServiceFixture.containerHandle(inv.getArgument(0)));
        service.createReplicationGroup(request("sharded", "enabled"));

        assertEquals("SnapshotAlreadyExistsFault", fault(() -> service.deleteReplicationGroup("source", "taken")));
        assertEquals("InvalidParameterValue", fault(() -> service.deleteReplicationGroup("sharded", "last")));

        assertEquals("source", service.getReplicationGroup("source").getReplicationGroupId());
        assertEquals("sharded", service.getReplicationGroup("sharded").getReplicationGroupId());
    }

    private void group(String id) {
        service.createReplicationGroup(id, "group " + id, AuthMode.NO_AUTH, null, "us-east-1");
    }

    private static ElastiCacheService.CreateReplicationGroupRequest request(String id, String clusterMode) {
        return new ElastiCacheService.CreateReplicationGroupRequest(id, "group " + id, AuthMode.NO_AUTH, null,
                "us-east-1", null, null, null, null, null, clusterMode,
                "enabled".equals(clusterMode) ? 2 : null, null, null, null, null, null, null, Map.of(), null, null);
    }

    private static ElastiCacheService.CreateCacheClusterRequest clusterRequest(String id, String snapshotName,
                                                                                List<String> snapshotArns) {
        return new ElastiCacheService.CreateCacheClusterRequest(id, "valkey", null, null, 1, null, AuthMode.NO_AUTH,
                null, null, null, null, null, null, null, null, null, null, null, "us-east-1", Map.of(), null, null,
                null, null, null, null, snapshotName, snapshotArns);
    }

    private static String fault(Runnable call) {
        return assertThrows(AwsException.class, call::run).getErrorCode();
    }
}
