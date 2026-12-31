package io.floci.aws.services.redshift;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.concurrent.ResetGate;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.Snapshot;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.testing.StateResets;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.lifecycle.Resettable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What permanently closing an account, or a reset of the state, removes of the provisioned clusters. */
class RedshiftAccountPurgeTest {
    private static final String CLOSED = "111111111111";
    private static final String OTHER = "222222222222";
    private static final String REGION = "us-east-1";

    @TempDir
    Path directory;

    private final RedshiftContainerManager containers = mock(RedshiftContainerManager.class);
    private final RedshiftProxyManager proxies = mock(RedshiftProxyManager.class);
    private final CountDownLatch working = new CountDownLatch(1);
    private final CountDownLatch finish = new CountDownLatch(1);
    private final ExecutorService executor = Executors.newFixedThreadPool(2);
    private AccountAwareStorageBackend<Cluster> clusters;
    private AccountAwareStorageBackend<Snapshot> snapshots;
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ServiceConfigAccess access = mock(ServiceConfigAccess.class);
    private StorageFactory factory;
    private RedshiftService service;

    @BeforeEach
    void setUp() {
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        when(config.defaultAccountId()).thenReturn(CLOSED);
        when(config.services().redshift().proxyBasePort()).thenReturn(7100);
        when(config.services().redshift().proxyMaxPort()).thenReturn(7109);
        when(config.services().redshift().endpointHost()).thenReturn(Optional.of("localhost"));
        when(access.storageMode("redshift")).thenReturn("persistent");
        when(containers.start(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RedshiftContainerHandle("container", "cluster", "127.0.0.1", 5432));
        doAnswer(invocation -> {
            Files.writeString(invocation.getArgument(3, Path.class), "-- dump");
            return null;
        }).when(containers).takeSnapshot(any(), any(), any(), any(Path.class));
        open();
    }

    /** Starts the service on what is stored in {@link #directory}. */
    private void open() {
        factory = new StorageFactory(config, access);
        clusters = factory.create("redshift", "redshift-clusters.json", new TypeReference<Map<String, Cluster>>() { });
        snapshots = factory.create("redshift", "redshift-snapshots.json",
                new TypeReference<Map<String, Snapshot>>() { });
        service = new RedshiftService(factory, containers, config, new RegionResolver(REGION, CLOSED), proxies,
                mock(DockerHostResolver.class), new RedshiftCredentialBroker(), null,
                JacksonConfig.jsonMapper(), null, null, null, null, null, null, null, allowServiceCalls(), null,
                null, access);
    }

    @AfterEach
    void stopWorkers() {
        finish.countDown();
        executor.shutdownNow();
    }

    // Catches: the closed account's database still running or its dumps still on disk, or another account's gone.
    @Test
    void purgingAnAccountRemovesItsClustersAndDumpsAndNothingOfAnotherAccount() throws Exception {
        Cluster warehouse = service.createCluster("warehouse", "dc2.large", "admin", "Secret123");
        Cluster paused = service.createCluster("paused", "dc2.large", "admin", "Secret123");
        service.pauseCluster("paused");
        warehouse.setSnapshotCopyDestinationRegion("us-west-2");
        warehouse.setSnapshotCopyEnabledAt(Instant.now().minusSeconds(60));
        clusters.putForAccount(CLOSED, "warehouse", warehouse);
        service.createSnapshot("nightly", "warehouse");
        service.runSnapshotCopies(Instant.now());
        assertTrue(Files.isDirectory(dumps(CLOSED).resolve("copies")));
        Cluster other = cluster("warehouse", 7105);
        service.reserveProxyPort(7105);
        clusters.putForAccount(OTHER, "warehouse", other);
        Path otherDump = Files.createDirectories(dumps(OTHER)).resolve("nightly.sql");
        Files.writeString(otherDump, "-- other");
        clearInvocations(containers, proxies);

        service.purgeAccount("333333333333");
        verify(containers, never()).stop(any(), any());
        verify(proxies, never()).stopProxy(any());
        assertTrue(Files.isDirectory(dumps(CLOSED)));

        service.purgeAccount(CLOSED);

        for (String identifier : List.of("warehouse", "paused")) {
            verify(proxies).stopProxy(CLOSED + ":" + identifier);
            verify(containers).stop(CLOSED, identifier);
            verify(proxies).forgetSpectrumRuntime(CLOSED + ":" + identifier);
        }
        assertTrue(clusters.scanForAccount(CLOSED, key -> true).isEmpty());
        assertFalse(Files.exists(dumps(CLOSED)));
        verify(containers, never()).stop(eq(OTHER), any());
        assertTrue(clusters.getForAccount(OTHER, "warehouse").isPresent());
        assertEquals("-- other", Files.readString(otherDump));

        // The sweep runs a purge again while anything of the account fails; the ports may be another's by then.
        assertTrue(service.reserveProxyPort(warehouse.getProxyPort()));
        assertTrue(service.reserveProxyPort(paused.getProxyPort()));
        assertFalse(service.reserveProxyPort(7105));
        service.purgeAccount(CLOSED);
        assertFalse(service.reserveProxyPort(warehouse.getProxyPort()));
    }

    // Catches: an account reported as cleaned up while its database runs on, or its port handed out while still bound.
    @Test
    void aClusterThatCannotBeStoppedFailsThePurgeAndIsStoppedByTheNext() {
        Cluster stuck = service.createCluster("stuck", "dc2.large", "admin", "Secret123");
        service.createCluster("warehouse", "dc2.large", "admin", "Secret123");
        service.createSnapshot("nightly", "warehouse");
        IllegalStateException daemonDown = new IllegalStateException("daemon down");
        doThrow(daemonDown).doNothing().when(containers).stop(CLOSED, "stuck");

        assertSame(daemonDown, assertThrows(IllegalStateException.class, () -> service.purgeAccount(CLOSED)));

        assertTrue(clusters.getForAccount(CLOSED, "stuck").isPresent());
        assertFalse(service.reserveProxyPort(stuck.getProxyPort()));
        assertTrue(clusters.getForAccount(CLOSED, "warehouse").isEmpty(), "one failure must not keep the rest");
        assertFalse(Files.exists(dumps(CLOSED)));

        service.purgeAccount(CLOSED);
        assertTrue(clusters.getForAccount(CLOSED, "stuck").isEmpty());
        assertTrue(service.reserveProxyPort(stuck.getProxyPort()));
    }

    // Catches: a run in memory that deletes the dumps another run keeps, or that no longer reads those of its seeds.
    @Test
    void aRunInMemoryReadsTheDumpsAnotherRunKeptAndLeavesThem() throws Exception {
        service.createCluster("warehouse", "dc2.large", "admin", "Secret123");
        Path kept = Path.of(service.createSnapshot("nightly", "warehouse").getSqlDump());
        assertEquals(dumps(CLOSED).toAbsolutePath(), kept.getParent());
        Snapshot automated = service.createSnapshot("automated", "warehouse");
        automated.setSnapshotType("automated");
        snapshots.putForAccount(CLOSED, "automated", automated);
        openInMemory();

        assertEquals(kept, service.tableRestoreSource("warehouse", "nightly").dump());
        service.restoreFromClusterSnapshot("restored", "nightly");
        verify(containers).restoreSnapshot(CLOSED, "restored", "admin", kept);
        Path copied = Path.of(service.copyClusterSnapshot("automated", "copied", null, null).getSqlDump());
        assertEquals("-- dump", Files.readString(copied));
        Path taken = Path.of(service.createSnapshot("taken", "warehouse").getSqlDump());
        assertFalse(copied.startsWith(dumps(CLOSED)) || taken.startsWith(dumps(CLOSED)));
        service.deleteSnapshot("nightly");
        service.deleteSnapshot("taken");
        assertTrue(Files.exists(kept));
        assertFalse(Files.exists(taken));

        service.purgeAccount(CLOSED);
        assertFalse(Files.exists(copied));
        service.clear();
        service.onStop(null);
        assertEquals("-- dump", Files.readString(kept));
        assertEquals("-- dump", Files.readString(Path.of(automated.getSqlDump())));
    }

    // Catches: a run in memory leaving data on disk that no record names any more.
    @Test
    void theDumpsOfARunInMemoryGoWithItOrAtTheNextStart() throws Exception {
        openInMemory();
        service.onStart(null);
        service.clear();
        service.purgeAccount(OTHER);
        service.onStop(null);
        assertFalse(Files.exists(directory.resolve("@memory")), "a run without snapshots leaves nothing behind");
        service.createCluster("warehouse", "dc2.large", "admin", "Secret123");
        Path dump = Path.of(service.createSnapshot("nightly", "warehouse").getSqlDump());
        assertTrue(Files.exists(dump));

        service.onStop(null);
        assertFalse(Files.exists(dump));

        Files.writeString(Files.createDirectories(dump.getParent()).resolve("killed.sql"), "-- dump");
        service.onStart(null);
        assertFalse(Files.exists(dump.getParent()));
    }

    private void openInMemory() {
        when(config.storage().memory().loadOnStart()).thenReturn(true);
        when(access.storageMode("redshift")).thenReturn("memory");
        open();
    }

    // Catches: a container a failed create could not remove running on, for which no cluster is on record.
    @Test
    void aBackendWithoutARecordIsStoppedAndAWorkgroupsLeftToServerless() {
        when(containers.clusterIdentifiers(CLOSED)).thenReturn(Set.of("left-over", "serverless_us-east-1_wg"));

        service.purgeAccount(CLOSED);

        verify(proxies).stopProxy(CLOSED + ":left-over");
        verify(containers).stop(CLOSED, "left-over");
        verify(containers, never()).stop(CLOSED, "serverless_us-east-1_wg");
    }

    // Catches: a create that was under way when the account closed leaving a container nobody removes.
    @Test
    void aPurgeWaitsForACreateAndRefusesTheNextUntilAReset() throws Exception {
        when(containers.start(any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            block();
            return new RedshiftContainerHandle("container", "late", "127.0.0.1", 5432);
        });
        Future<Cluster> creating = executor.submit(
                () -> service.createCluster("late", "dc2.large", "admin", "Secret123"));

        purgeWhileWorking(creating);

        verify(containers).stop(CLOSED, "late");
        assertTrue(clusters.scanForAccount(CLOSED, key -> true).isEmpty());
        clearInvocations(containers);
        AwsException refused = assertThrows(AwsException.class,
                () -> service.createCluster("later", "dc2.large", "admin", "Secret123"));
        assertEquals("ClusterNotFound", refused.getErrorCode());
        verify(containers, never()).start(any(), any(), any(), any(), any(), any());

        service.clear();
        assertEquals("available",
                service.createCluster("later", "dc2.large", "admin", "Secret123").getClusterStatus());
    }

    // Catches: a dump written after the purge deleted the account's directory.
    @Test
    void aPurgeWaitsForASnapshotAndDeletesItsDump() throws Exception {
        service.createCluster("warehouse", "dc2.large", "admin", "Secret123");
        doAnswer(invocation -> {
            block();
            Files.writeString(invocation.getArgument(3, Path.class), "-- dump");
            return null;
        }).when(containers).takeSnapshot(any(), any(), any(), any(Path.class));
        Future<Snapshot> taking = executor.submit(() -> service.createSnapshot("late", "warehouse"));

        purgeWhileWorking(taking);

        assertFalse(Files.exists(dumps(CLOSED)));
        AwsException refused = assertThrows(AwsException.class, () -> service.deleteSnapshot("late"));
        assertEquals("ClusterSnapshotNotFound", refused.getErrorCode());
        assertTrue(snapshots.getForAccount(CLOSED, "late").isPresent(), "the storage goes after every purge");
    }

    // Catches: a restart that brings the closed account's clusters up again while the sweep purges it.
    @Test
    void aPurgeWaitsForARecoveryAtStartupAndNoOtherClusterOfTheAccountIsRecovered() throws Exception {
        clusters.putForAccount(CLOSED, "first", cluster("first", 7101));
        clusters.putForAccount(CLOSED, "second", cluster("second", 7102));
        clusters.putForAccount(OTHER, "third", cluster("third", 7103));
        when(containers.adoptOrStart(any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            if (CLOSED.equals(invocation.getArgument(0))) {
                block();
            }
            return new RedshiftContainerHandle("container", invocation.getArgument(1), "127.0.0.1", 5432);
        });
        Future<?> starting = executor.submit(() -> service.onStart(null));

        purgeWhileWorking(starting);

        verify(containers).adoptOrStart(eq(CLOSED), any(), any(), any(), any(), any());
        verify(containers).adoptOrStart(eq(OTHER), eq("third"), any(), any(), any(), any());
        verify(containers).stop(CLOSED, "first");
        verify(containers).stop(CLOSED, "second");
        assertTrue(clusters.scanForAccount(CLOSED, key -> true).isEmpty());
        assertTrue(clusters.getForAccount(OTHER, "third").isPresent());
    }

    // Catches: the copy of a cluster's data that a failed reboot of an earlier version kept staying on disk for good.
    @Test
    void theDumpAFailedRebootOnceKeptGoesWithTheAccount() throws Exception {
        service.createCluster("warehouse", "dc2.large", "admin", "Secret123");
        Path kept = Files.createDirectories(dumps(CLOSED).resolve("reboots")).resolve("warehouse-1.sql");
        Files.writeString(kept, "-- dump");

        service.purgeAccount(CLOSED);
        assertFalse(Files.exists(dumps(CLOSED)));
    }

    // Catches: a cluster stored before records named their account not coming back at startup, or staying for good.
    @Test
    void aClusterStoredWithoutAnAccountIsRecoveredAndRemovedLikeAnyOther() throws Exception {
        clusters.putForAccount(CLOSED, "old", cluster("old", 7101));
        factory.shutdownAll();
        Path stored = directory.resolve("redshift-clusters.json");
        Files.writeString(stored, Files.readString(stored).replace(CLOSED + "/old", "old"));
        open();
        assertTrue(clusters.getLegacyForAccount(CLOSED, "old").isPresent());
        when(containers.adoptOrStart(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RedshiftContainerHandle("container", "old", "127.0.0.1", 5432));

        service.onStart(null);
        verify(containers).adoptOrStart(eq(CLOSED), eq("old"), any(), any(), any(), any());
        service.purgeAccount(CLOSED);

        verify(containers).stop(CLOSED, "old");
        assertTrue(clusters.scanAllAccountEntries(key -> true).isEmpty());
        assertTrue(service.reserveProxyPort(7101));
    }

    // Catches: containers, proxies, ports and dumps that outlive the records which name them.
    @Test
    void aResetRemovesTheClustersAndDumpsOfEveryAccount() throws Exception {
        Cluster warehouse = service.createCluster("warehouse", "dc2.large", "admin", "Secret123");
        service.createSnapshot("nightly", "warehouse");
        clusters.putForAccount(OTHER, "sales", cluster("sales", 7105));
        service.reserveProxyPort(7105);
        Files.writeString(Files.createDirectories(dumps(OTHER)).resolve("nightly.sql"), "-- other");
        when(containers.accountIds()).thenReturn(Set.of(OTHER));
        when(containers.clusterIdentifiers(OTHER)).thenReturn(Set.of("left-over", "serverless_us-east-1_wg"));
        clearInvocations(containers, proxies);

        reset(service);

        verify(proxies).stopProxy(CLOSED + ":warehouse");
        verify(containers).stopForReset(CLOSED, "warehouse");
        verify(proxies).stopProxy(OTHER + ":sales");
        verify(containers).stopForReset(OTHER, "sales");
        verify(containers).stop(OTHER, "left-over");
        verify(containers, never()).stop(OTHER, "serverless_us-east-1_wg");
        assertTrue(clusters.scanAllAccountEntries(key -> true).isEmpty());
        assertFalse(Files.exists(directory.resolve("redshift-dumps")));
        assertTrue(service.reserveProxyPort(7105));
        assertEquals(warehouse.getProxyPort(),
                service.createCluster("warehouse", "dc2.large", "admin", "Secret123").getProxyPort());
    }

    // Catches: a reset that wipes the record of a container that still runs, so that no later one can remove it.
    @Test
    void aClusterThatCannotBeStoppedFailsTheResetAndIsStoppedByTheNext() {
        Cluster stuck = service.createCluster("stuck", "dc2.large", "admin", "Secret123");
        service.createCluster("warehouse", "dc2.large", "admin", "Secret123");
        service.createSnapshot("nightly", "warehouse");
        doThrow(new IllegalStateException("daemon down")).doNothing().when(containers).stopForReset(CLOSED, "stuck");

        assertThrows(IllegalStateException.class, () -> reset(service));

        assertTrue(clusters.getForAccount(CLOSED, "stuck").isPresent());
        assertFalse(service.reserveProxyPort(stuck.getProxyPort()));
        assertTrue(clusters.getForAccount(CLOSED, "warehouse").isEmpty(), "one failure must not keep the rest");
        assertTrue(Files.exists(Path.of(snapshots.getForAccount(CLOSED, "nightly").orElseThrow().getSqlDump())),
                "a snapshot that stays on record keeps its dump");

        reset(service);
        assertTrue(clusters.getForAccount(CLOSED, "stuck").isEmpty());
        assertTrue(service.reserveProxyPort(stuck.getProxyPort()));
        assertFalse(Files.exists(dumps(CLOSED)));
    }

    // Catches: a create that was under way during the reset leaving a container nobody removes.
    @Test
    void aResetWaitsForACreateAndRefusesTheNextUntilItIsOver() throws Exception {
        service.gate = new ResetGate("Redshift", Duration.ofSeconds(3));
        when(containers.start(any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            block();
            return new RedshiftContainerHandle("container", "late", "127.0.0.1", 5432);
        });
        Future<Cluster> creating = executor.submit(
                () -> service.createCluster("late", "dc2.large", "admin", "Secret123"));
        assertTrue(working.await(5, TimeUnit.SECONDS));

        assertUnavailable(() -> reset(service));
        verify(containers, never()).stopForReset(any(), any());
        Future<?> resetting = executor.submit(() -> reset(service));
        assertThrows(TimeoutException.class, () -> resetting.get(200, TimeUnit.MILLISECONDS));
        assertUnavailable(() -> service.createCluster("later", "dc2.large", "admin", "Secret123"));
        finish.countDown();
        creating.get(5, TimeUnit.SECONDS);
        resetting.get(5, TimeUnit.SECONDS);

        verify(containers).stopForReset(CLOSED, "late");
        assertTrue(clusters.scanAllAccountEntries(key -> true).isEmpty());
        assertEquals("available",
                service.createCluster("later", "dc2.large", "admin", "Secret123").getClusterStatus());
    }

    // Catches: clusters gone, or refused for good, after a reset that another service did not let happen.
    @Test
    void aResetAnotherServiceRefusesLeavesTheClustersAlone() {
        service.createCluster("warehouse", "dc2.large", "admin", "Secret123");
        Resettable refusing = mock(Resettable.class);
        IllegalStateException refusal = new IllegalStateException("busy");
        doThrow(refusal).when(refusing).checkReset();

        assertSame(refusal, assertThrows(IllegalStateException.class, () -> reset(service, refusing)));

        verify(containers, never()).stopForReset(any(), any());
        assertEquals("nightly", service.createSnapshot("nightly", "warehouse").getSnapshotIdentifier());
    }

    // Catches: a cluster whose container the recovery at startup brings up again after the reset removed it.
    @Test
    void aResetDuringTheRecoveryAtStartupLeavesNoContainer() throws Exception {
        for (int i = 0; i < 4; i++) {
            clusters.putForAccount(i % 2 == 0 ? CLOSED : OTHER, "cluster-" + i, cluster("cluster-" + i, 7101 + i));
        }
        Set<String> running = ConcurrentHashMap.newKeySet();
        when(containers.adoptOrStart(any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            block();
            running.add(invocation.getArgument(1));
            return new RedshiftContainerHandle("container", invocation.getArgument(1), "127.0.0.1", 5432);
        });
        doAnswer(invocation -> running.remove(invocation.<String>getArgument(1)))
                .when(containers).stopForReset(any(), any());
        Future<?> starting = executor.submit(() -> service.onStart(null));
        assertTrue(working.await(5, TimeUnit.SECONDS));
        Future<?> resetting = executor.submit(() -> reset(service));
        assertThrows(TimeoutException.class, () -> resetting.get(200, TimeUnit.MILLISECONDS));
        finish.countDown();
        starting.get(5, TimeUnit.SECONDS);
        resetting.get(5, TimeUnit.SECONDS);

        assertEquals(Set.of(), running);
        assertTrue(clusters.scanAllAccountEntries(key -> true).isEmpty());
    }

    private void reset(Resettable... services) {
        StateResets.reset(factory, services);
    }

    private static void assertUnavailable(Runnable work) {
        AwsException refused = assertThrows(AwsException.class, work::run);
        assertEquals("ServiceUnavailable", refused.getErrorCode());
        assertEquals(503, refused.getHttpStatus());
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Purges the account while {@code work} is blocked, and has both end. */
    private void purgeWhileWorking(Future<?> work) throws Exception {
        assertTrue(working.await(5, TimeUnit.SECONDS));
        Future<?> purge = executor.submit(() -> service.purgeAccount(CLOSED));
        assertThrows(TimeoutException.class, () -> purge.get(200, TimeUnit.MILLISECONDS));
        finish.countDown();
        work.get(5, TimeUnit.SECONDS);
        purge.get(5, TimeUnit.SECONDS);
    }

    private void block() throws InterruptedException {
        working.countDown();
        assertTrue(finish.await(10, TimeUnit.SECONDS));
    }

    private Path dumps(String accountId) {
        return directory.resolve("redshift-dumps").resolve(accountId);
    }

    private static Cluster cluster(String identifier, int proxyPort) {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier(identifier);
        cluster.setNodeType("dc2.large");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("Secret123");
        cluster.setClusterStatus("available");
        cluster.setSnapshotRegion(REGION);
        cluster.setProxyPort(proxyPort);
        return cluster;
    }
}
