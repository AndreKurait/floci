package io.floci.aws.services.redshift;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.Snapshot;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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

/** What permanently closing an account removes of its provisioned clusters, and what it leaves alone. */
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
    private RedshiftService service;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        when(config.defaultAccountId()).thenReturn(CLOSED);
        when(config.services().redshift().proxyBasePort()).thenReturn(7100);
        when(config.services().redshift().proxyMaxPort()).thenReturn(7109);
        when(config.services().redshift().endpointHost()).thenReturn(Optional.of("localhost"));
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode("redshift")).thenReturn("persistent");
        StorageFactory factory = new StorageFactory(config, access);
        clusters = factory.create("redshift", "redshift-clusters.json", new TypeReference<Map<String, Cluster>>() { });
        snapshots = factory.create("redshift", "redshift-snapshots.json",
                new TypeReference<Map<String, Snapshot>>() { });
        when(containers.start(any(), any(), any(), any(), any(), any()))
                .thenReturn(new RedshiftContainerHandle("container", "cluster", "127.0.0.1", 5432));
        doAnswer(invocation -> {
            Files.writeString(invocation.getArgument(3, Path.class), "-- dump");
            return null;
        }).when(containers).takeSnapshot(any(), any(), any(), any(Path.class));
        service = new RedshiftService(factory, containers, config, new RegionResolver(REGION, CLOSED), proxies,
                mock(DockerHostResolver.class), new RedshiftCredentialBroker(), allowServiceCalls());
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
