package io.floci.aws.services.docdb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.concurrent.ResetGate;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.docdb.container.DocDbContainerHandle;
import io.floci.aws.services.docdb.container.DocDbContainerManager;
import io.floci.aws.services.docdb.model.DocDbCluster;
import io.floci.aws.services.docdb.model.DocDbInstance;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.testing.KilledProcess;
import io.floci.aws.testing.StateResets;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * #5664: a DocumentDB cluster's container comes back when Floci restarts, on its volume and with its password, and
 * goes with its volume when the state is reset or its account closed.
 */
class DocDbRestartTest {

    private static final String DEFAULT_ACCOUNT = "000000000000";

    private final AtomicInteger started = new AtomicInteger();
    /** The Region requests are signed for, which a test switches to create a cluster elsewhere. */
    private volatile String requestRegion = "us-east-1";
    /** Fails every write of an available instance, once set. */
    private final AtomicBoolean refuseAvailableInstances = new AtomicBoolean();
    /** An instance and status, {@code id:status}, the instance store refuses to write once. */
    private volatile String refuseInstance;
    /** Runs once, inside the next read of instance {@code c-1}. */
    private volatile Runnable onInstanceRead;
    /** The cluster whose marking for the restore the cluster store refuses to write. */
    private volatile String refuseMarking;
    private final AtomicBoolean shuttingDown = new AtomicBoolean();
    private EmulatorConfig config;
    private Ec2Service ec2Service;
    private RegionResolver regionResolver;
    private EmulatorConfig.DocDbServiceConfig docdbConfig;
    private DocDbContainerManager containers;
    private StorageBackend<String, DocDbCluster> clusterStore;
    private DocDbService service;
    private RdsService rdsService;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(inv -> {
            StorageBackend<String, Object> store = AccountAwareStorageBackend.inMemory(DEFAULT_ACCOUNT);
            if ("docdb-clusters.json".equals(inv.getArgument(1))) {
                AccountAwareStorageBackend<DocDbCluster> clustersStore =
                        new AccountAwareStorageBackend<>(new ClusterStore(), null, DEFAULT_ACCOUNT);
                clusterStore = clustersStore;
                return clustersStore;
            }
            if ("docdb-instances.json".equals(inv.getArgument(1))) {
                return new AccountAwareStorageBackend<>(new InstanceStore(), null, DEFAULT_ACCOUNT);
            }
            return store;
        });
        config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig servicesConfig = mock(EmulatorConfig.ServicesConfig.class);
        docdbConfig = mock(EmulatorConfig.DocDbServiceConfig.class);
        EmulatorConfig.StorageConfig storageConfig = mock(EmulatorConfig.StorageConfig.class);
        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.docdb()).thenReturn(docdbConfig);
        when(docdbConfig.mock()).thenReturn(false);
        when(docdbConfig.defaultImage()).thenReturn("mongo:7.0");
        when(config.hostname()).thenReturn(Optional.of("localhost"));
        when(config.storage()).thenReturn(storageConfig);
        when(storageConfig.mode()).thenReturn("persistent");

        regionResolver = spy(new RegionResolver("us-east-1", DEFAULT_ACCOUNT));
        doAnswer(inv -> requestRegion).when(regionResolver).getRegion();
        containers = mock(DocDbContainerManager.class);
        startsContainers();
        when(containers.isShuttingDown()).thenAnswer(inv -> shuttingDown.get());
        rdsService = mock(RdsService.class);
        when(rdsService.isManagedClusterParameterGroup(any())).thenReturn(true);
        ec2Service = mock(Ec2Service.class);
        when(ec2Service.resolveDefaultSecurityGroupId(anyString()))
                .thenAnswer(inv -> Ec2Service.defaultSecurityGroupId(inv.getArgument(0), DEFAULT_ACCOUNT));
        service = new DocDbService(config, regionResolver, containers, storageFactory, rdsService, ec2Service,
                mock(KmsService.class));
    }

    @Test
    void eachClustersContainerStartsAgainOnItsVolumeWithItsPassword() {
        DocDbCluster orders = service.createDbCluster("orders", null, "admin", "secret-a", false);
        service.createDbInstance("orders-1", "orders", null, null, false);
        String before = orders.getContainerId();
        int portBefore = orders.getPort();
        requestRegion = "eu-west-1";
        DocDbCluster other = service.createDbCluster("orders", null, "owner", "secret-b", false);
        requestRegion = "us-east-1";
        String otherBefore = other.getContainerId();
        assertEquals("secret-a", orders.getMasterPassword());
        clearInvocations(containers);

        service.restorePersistedRuntime().join();

        verify(containers).tryStart("orders", "mongo:7.0", "admin", "secret-a", "us-east-1", orders.getVolumeId());
        verify(containers).tryStart("orders", "mongo:7.0", "owner", "secret-b", "eu-west-1", other.getVolumeId());
        DocDbCluster restored = service.getDbCluster("orders");
        assertEquals("available", restored.getStatus());
        assertNotEquals(before, restored.getContainerId());
        assertNotEquals(portBefore, restored.getPort());
        DocDbInstance instance = service.getDbInstance("orders-1");
        assertEquals("available", instance.getStatus());
        assertEquals(restored.getPort(), instance.getPort());
        DocDbCluster restoredOther = service.getDbCluster("orders", "eu-west-1");
        assertEquals("available", restoredOther.getStatus());
        assertNotEquals(otherBefore, restoredOther.getContainerId());
        assertNotEquals(restored.getContainerId(), restoredOther.getContainerId());
    }

    @Test
    void aRenamedClusterKeepsItsContainerAndComesBackOnItsVolume() {
        DocDbCluster orders = service.createDbCluster("orders", null, "admin", "secret", false);
        service.createDbInstance("orders-1", "orders", null, null, false);
        String container = orders.getContainerId();
        clearInvocations(containers);

        service.renameDbCluster("orders", "Billing");
        service.renameDbInstance("orders-1", "Billing-1");

        verify(containers).renameCluster(container, "us-east-1", "billing");
        verifyNoMoreInteractions(containers);
        assertEquals(container, service.getDbCluster("billing").getContainerId());

        service.restorePersistedRuntime().join();

        verify(containers).tryStart("billing", "mongo:7.0", "admin", "secret", "us-east-1", orders.getVolumeId());
        assertEquals("available", service.getDbCluster("billing").getStatus());
        assertEquals("available", service.getDbInstance("billing-1").getStatus());
    }

    @Test
    void aRenameThatFailsLeavesTheClusterAndInstanceAsTheyWere() {
        DocDbCluster orders = service.createDbCluster("orders", null, "admin", "secret", false);
        DocDbInstance member = service.createDbInstance("orders-1", "orders", null, null, false);
        String clusterArn = orders.getDbClusterArn();
        String memberArn = member.getDbInstanceArn();
        IllegalStateException failure = new IllegalStateException("refused");
        doThrow(failure).when(containers).renameCluster(any(), any(), eq("billing"));
        doNothing().doThrow(failure).when(rdsService).renameTags(any(), any(), any(), any());

        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> service.renameDbCluster("orders", "billing")));
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> service.renameDbInstance("orders-1", "billing-1")));

        assertSame(orders, service.getDbCluster("orders"));
        assertSame(member, service.getDbInstance("orders-1"));
        assertEquals("orders", orders.getDbClusterIdentifier());
        assertEquals(clusterArn, orders.getDbClusterArn());
        assertEquals(List.of("orders-1"), orders.getDbClusterMembers());
        assertEquals("orders-1", member.getDbInstanceIdentifier());
        assertEquals(memberArn, member.getDbInstanceArn());
        assertEquals("orders", member.getDbClusterIdentifier());
        assertFalse(service.hasCluster("billing", "us-east-1"));
        assertFalse(service.hasInstance("billing-1", "us-east-1"));
        assertNull(orders.getRenamedFrom());
        assertNull(member.getRenamedFrom());
        verify(containers).renameCluster(orders.getContainerId(), "us-east-1", "orders");
    }

    @ParameterizedTest
    @CsvSource({"orders, true", "orders-1, false"})
    void aRenameKilledAfterAnyWriteIsFinishedAtTheNextStart(String id, boolean cluster, @TempDir Path directory) {
        boolean killed = true;
        for (int writes = 0; killed; writes++) {
            Path files = directory.resolve("killed-after-" + writes);
            KilledProcess process = new KilledProcess();
            DocDbService before = storedIn(files, process);
            DocDbCluster stored = before.createDbCluster("orders", null, "admin", "secret", false);
            before.createDbInstance("orders-1", "orders", null, null, false);
            String container = stored.getContainerId();
            process.killAfter(writes);
            killed = KilledProcess.cutsShort(() -> {
                if (cluster) {
                    before.renameDbCluster(id, "renamed");
                } else {
                    before.renameDbInstance(id, "renamed");
                }
            });
            clearInvocations(containers);

            service = storedIn(files, new KilledProcess());
            service.restorePersistedRuntime().join();

            String now = writes == 0 ? id : "renamed";
            String orders = cluster ? now : "orders";
            String member = cluster ? "orders-1" : now;
            assertEquals(List.of(orders), service.listDbClusters(null).stream()
                    .map(DocDbCluster::getDbClusterIdentifier).toList());
            assertEquals(List.of(member), service.listDbInstances(null).stream()
                    .map(DocDbInstance::getDbInstanceIdentifier).toList());
            assertEquals(List.of(member), service.getDbCluster(orders).getDbClusterMembers());
            assertEquals(orders, service.getDbInstance(member).getDbClusterIdentifier());
            assertEquals("available", service.getDbInstance(member).getStatus());
            assertNull(service.getDbCluster(orders).getRenamedFrom());
            assertNull(service.getDbInstance(member).getRenamedFrom());
            InOrder order = inOrder(containers);
            order.verify(containers, times(cluster && killed && writes > 0 ? 1 : 0))
                    .renameCluster(container, "us-east-1", "renamed");
            order.verify(containers).tryStart(orders, "mongo:7.0", "admin", "secret", "us-east-1",
                    stored.getVolumeId());
        }
    }

    @ParameterizedTest
    @CsvSource({"orders, true", "orders-1, false"})
    void aStartKilledWhileItFinishesARenameLeavesItToTheNextOne(String id, boolean cluster, @TempDir Path directory) {
        boolean killed = true;
        for (int writes = 0; killed; writes++) {
            Path files = directory.resolve("killed-after-" + writes);
            KilledProcess renaming = new KilledProcess();
            DocDbService before = storedIn(files, renaming);
            String volume = before.createDbCluster("orders", null, "admin", "secret", false).getVolumeId();
            before.createDbInstance("orders-1", "orders", null, null, false);
            renaming.killAfter(1);
            assertTrue(KilledProcess.cutsShort(() -> {
                if (cluster) {
                    before.renameDbCluster(id, "renamed");
                } else {
                    before.renameDbInstance(id, "renamed");
                }
            }));

            KilledProcess finishing = new KilledProcess();
            DocDbService started = storedIn(files, finishing);
            finishing.killAfter(writes);
            // Only what a start does before it returns is killed: that is where it finishes the renames.
            killed = KilledProcess.cutsShort(() -> started.restorePersistedRuntime()
                    .exceptionally(failure -> null).join());
            service = storedIn(files, new KilledProcess());
            service.restorePersistedRuntime().join();

            String orders = cluster ? "renamed" : "orders";
            String member = cluster ? "orders-1" : "renamed";
            assertEquals(List.of(orders), service.listDbClusters(null).stream()
                    .map(DocDbCluster::getDbClusterIdentifier).toList());
            assertEquals(List.of(member), service.listDbInstances(null).stream()
                    .map(DocDbInstance::getDbInstanceIdentifier).toList());
            assertEquals(List.of(member), service.getDbCluster(orders).getDbClusterMembers());
            assertEquals(orders, service.getDbInstance(member).getDbClusterIdentifier());
            assertEquals("available", service.getDbInstance(member).getStatus());
            assertEquals(volume, service.getDbCluster(orders).getVolumeId());
            assertNull(service.getDbCluster(orders).getRenamedFrom());
            assertNull(service.getDbInstance(member).getRenamedFrom());
        }
    }

    @Test
    void aClusterWhoseContainerKeepsTheFormerNameIsNotStartedBesideIt(@TempDir Path directory) {
        KilledProcess process = new KilledProcess();
        DocDbService before = storedIn(directory, process);
        DocDbCluster orders = before.createDbCluster("orders", null, "admin", "secret", false);
        process.killAfter(1);
        assertTrue(KilledProcess.cutsShort(() -> before.renameDbCluster("orders", "billing")));
        clearInvocations(containers);
        doThrow(new IllegalStateException("refused")).when(containers).renameCluster(any(), any(), any());

        service = storedIn(directory, new KilledProcess());
        assertThrows(CompletionException.class, () -> service.restorePersistedRuntime().join());

        verify(containers, never()).tryStart(any(), any(), any(), any(), any(), any());
        assertEquals(orders.getContainerId(), service.getDbCluster("billing").getContainerId());

        doNothing().when(containers).renameCluster(any(), any(), any());
        service = storedIn(directory, new KilledProcess());
        service.restorePersistedRuntime().join();

        verify(containers).tryStart("billing", "mongo:7.0", "admin", "secret", "us-east-1", orders.getVolumeId());
        assertEquals("available", service.getDbCluster("billing").getStatus());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRenameLeftUnfinishedIsFinishedBeforeTheNextOneUnlessItsNameIsTaken(boolean taken, @TempDir Path directory) {
        KilledProcess process = new KilledProcess();
        DocDbService before = storedIn(directory, process);
        before.createDbCluster("orders", null, "admin", "secret", false);
        before.createDbInstance("orders-1", "orders", null, null, false);
        process.killAfter(1);
        assertTrue(KilledProcess.cutsShort(() -> before.renameDbCluster("orders", "billing")));
        DocDbService next = storedIn(directory, new KilledProcess());
        if (taken) {
            next.createDbCluster("orders", null, "admin", "secret", false);
        }

        next.renameDbCluster("billing", "sales");

        String arn = "arn:aws:rds:us-east-1:000000000000:cluster:";
        verify(rdsService, times(taken ? 0 : 1))
                .renameTags(any(), eq("us-east-1"), eq(arn + "orders"), eq(arn + "billing"));
        verify(rdsService).renameTags(any(), eq("us-east-1"), eq(arn + "billing"), eq(arn + "sales"));
        assertEquals("sales", next.getDbInstance("orders-1").getDbClusterIdentifier());
        assertNull(next.getDbCluster("sales").getRenamedFrom());
    }

    /** A service whose records are kept in {@code directory}. */
    private DocDbService storedIn(Path directory, KilledProcess process) {
        StorageFactory files = mock(StorageFactory.class);
        when(files.create(anyString(), anyString(), any())).thenAnswer(inv ->
                process.store(directory.resolve(inv.<String>getArgument(1)), inv.getArgument(2), DEFAULT_ACCOUNT));
        return new DocDbService(config, regionResolver, containers, files, rdsService, ec2Service,
                mock(KmsService.class));
    }

    @Test
    void aClusterIsInMaintenanceAndItsInstancesStartingWhileItsContainerComesBack() throws Exception {
        service.createDbCluster("c", null, "admin", "secret", false);
        service.createDbInstance("c-1", "c", null, null, false);
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockStarts(starting, release);

        CompletableFuture<Void> restore = service.restorePersistedRuntime();
        assertEquals("maintenance", service.getDbCluster("c").getStatus());
        assertEquals("starting", service.getDbInstance("c-1").getStatus());
        assertTrue(starting.await(10, TimeUnit.SECONDS));
        assertEquals("maintenance", service.getDbCluster("c").getStatus());
        release.countDown();
        restore.join();

        assertEquals("available", service.getDbCluster("c").getStatus());
        assertEquals("available", service.getDbInstance("c-1").getStatus());
    }

    @Test
    void withNoDockerDaemonAClusterComesBackWithoutAContainer() {
        service.createDbCluster("c", null, "admin", "secret", false);
        service.createDbInstance("c-1", "c", null, null, false);
        doReturn(null).when(containers).tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any());

        service.restorePersistedRuntime().join();

        DocDbCluster cluster = service.getDbCluster("c");
        assertEquals("available", cluster.getStatus());
        assertNull(cluster.getContainerId());
        assertEquals("localhost", cluster.getEndpoint());
        assertEquals(27017, cluster.getPort());
        assertEquals("available", service.getDbInstance("c-1").getStatus());
        assertEquals(27017, service.getDbInstance("c-1").getPort());
    }

    @Test
    void aClusterWhoseContainerDoesNotStartIsLeftWithoutOneAndTriedAgainAtTheNextStart() {
        service.createDbCluster("bad", null, "admin", "secret", false);
        service.createDbInstance("bad-1", "bad", null, null, false);
        service.createDbCluster("good", null, "admin", "secret", false);
        doThrow(new IllegalStateException("no such image: mongo:7.0"))
                .when(containers).tryStart(eq("bad"), anyString(), anyString(), anyString(), anyString(), any());

        CompletionException failure = assertThrows(CompletionException.class,
                () -> service.restorePersistedRuntime().join());

        assertTrue(failure.getCause().getMessage().contains("bad"), failure.getCause().getMessage());
        assertEquals("available", service.getDbCluster("good").getStatus());
        DocDbCluster bad = service.getDbCluster("bad");
        assertEquals("available", bad.getStatus());
        assertNull(bad.getContainerId());
        assertEquals("failed", service.getDbInstance("bad-1").getStatus());

        startsContainers();
        service.restorePersistedRuntime().join();
        assertNotNull(service.getDbCluster("bad").getContainerId());
        assertEquals("available", service.getDbInstance("bad-1").getStatus());
    }

    @Test
    void aClusterRecordedBeforeThePasswordWasKeptReadsItFromTheContainerItLeft() {
        DocDbCluster cluster = service.createDbCluster("c", null, "admin", "secret", false);
        String leftBehind = cluster.getContainerId();
        cluster.setMasterPassword(null);
        when(containers.survivingMasterPassword(leftBehind)).thenReturn("from-its-env");

        service.restorePersistedRuntime().join();

        verify(containers).tryStart("c", "mongo:7.0", "admin", "from-its-env", "us-east-1", cluster.getVolumeId());
        assertEquals("from-its-env", service.getDbCluster("c").getMasterPassword());
    }

    @Test
    void aPasswordReadFromTheContainerLeftBehindIsKeptEvenWhenTheStartFails() {
        DocDbCluster cluster = service.createDbCluster("c", null, "admin", "secret", false);
        when(containers.survivingMasterPassword(cluster.getContainerId())).thenReturn("from-its-env");
        cluster.setMasterPassword(null);
        doThrow(new IllegalStateException("no such image: mongo:7.0"))
                .when(containers).tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any());

        assertThrows(CompletionException.class, () -> service.restorePersistedRuntime().join());

        assertEquals("from-its-env", service.getDbCluster("c").getMasterPassword());
        startsContainers();
        clearInvocations(containers);
        service.restorePersistedRuntime().join();
        verify(containers).tryStart("c", "mongo:7.0", "admin", "from-its-env", "us-east-1", cluster.getVolumeId());
    }

    @Test
    void aClusterWithNoPasswordToStartWithIsLeftWithoutAContainer() {
        DocDbCluster cluster = service.createDbCluster("c", null, "admin", "secret", false);
        service.createDbInstance("c-1", "c", null, null, false);
        cluster.setMasterPassword(null);
        clearInvocations(containers);

        CompletionException failure = assertThrows(CompletionException.class,
                () -> service.restorePersistedRuntime().join());

        assertTrue(failure.getCause().getCause().getMessage().contains("before Floci kept master passwords"),
                failure.getCause().getCause().getMessage());
        verify(containers, never()).tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any());
        assertNull(service.getDbCluster("c").getContainerId());
        assertEquals("failed", service.getDbInstance("c-1").getStatus());
    }

    @Test
    void aClusterRecordedBeforeItsDataWasKeptGetsAVolumeOfItsOwn() {
        DocDbCluster cluster = service.createDbCluster("c", null, "admin", "secret", false);
        cluster.setVolumeId(null);
        clearInvocations(containers);

        service.restorePersistedRuntime().join();

        ArgumentCaptor<String> volume = ArgumentCaptor.forClass(String.class);
        verify(containers).tryStart(eq("c"), anyString(), anyString(), anyString(), anyString(), volume.capture());
        assertNotNull(volume.getValue());
        assertEquals(volume.getValue(), service.getDbCluster("c").getVolumeId());
    }

    @Test
    void aDeleteFlociDidNotLiveToFinishIsFinishedAtStartup() {
        DocDbCluster cluster = service.createDbCluster("c", null, "admin", "secret", false);
        cluster.setStatus("deleting");
        clearInvocations(containers);

        service.restorePersistedRuntime().join();

        assertFalse(service.hasCluster("c"));
        verify(containers).stop(argThat(handle -> cluster.getContainerId().equals(handle.getContainerId())));
        verify(containers).removeStorage(cluster.getVolumeId());
        verify(containers, never()).tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void aClusterDeletedDuringItsRestoreGoesOnceItsContainerHasStarted() throws Exception {
        DocDbCluster cluster = service.createDbCluster("c", null, "admin", "secret", false);
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockStarts(starting, release);

        CompletableFuture<Void> restore = service.restorePersistedRuntime();
        assertTrue(starting.await(10, TimeUnit.SECONDS));
        service.deleteDbCluster("c");
        assertEquals("deleting", service.getDbCluster("c").getStatus());
        verify(containers, never()).removeStorage(any());
        release.countDown();
        restore.join();

        assertFalse(service.hasCluster("c"));
        verify(containers).stop(argThat(handle -> "container-2".equals(handle.getContainerId())));
        verify(containers).removeStorage(cluster.getVolumeId());
    }

    @Test
    void aSecondDeleteDuringTheRestoreStillWaitsForTheContainer() throws Exception {
        service.createDbCluster("c", null, "admin", "secret", false);
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockStarts(starting, release);

        CompletableFuture<Void> restore = service.restorePersistedRuntime();
        assertTrue(starting.await(10, TimeUnit.SECONDS));
        service.deleteDbCluster("c");
        service.deleteDbCluster("c");
        assertEquals("deleting", service.getDbCluster("c").getStatus());
        release.countDown();
        restore.join();

        assertFalse(service.hasCluster("c"));
        verify(containers).stop(argThat(handle -> "container-2".equals(handle.getContainerId())));
    }

    @Test
    void noInstanceJoinsAClusterWhileItsContainerComesBackOrItWaitsToBeDeleted() throws Exception {
        service.createDbCluster("c", null, "admin", "secret", false);
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockStarts(starting, release);

        CompletableFuture<Void> restore = service.restorePersistedRuntime();
        assertTrue(starting.await(10, TimeUnit.SECONDS));
        AwsException whileStarting = assertThrows(AwsException.class,
                () -> service.createDbInstance("c-1", "c", null, null, false));
        service.deleteDbCluster("c");
        AwsException whileDeleting = assertThrows(AwsException.class,
                () -> service.createDbInstance("c-1", "c", null, null, false));
        release.countDown();
        restore.join();

        for (AwsException refused : List.of(whileStarting, whileDeleting)) {
            assertEquals("InvalidDBClusterStateFault", refused.getErrorCode());
            assertEquals(400, refused.getHttpStatus());
        }
        assertFalse(service.hasCluster("c"));
        assertFalse(service.hasInstance("c-1"));
    }

    @Test
    void aClusterDeletedWhileItsStartFailsIsStillRemoved() throws Exception {
        service.createDbCluster("c", null, "admin", "secret", false);
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            starting.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            throw new IllegalStateException("no such image: mongo:7.0");
        }).when(containers).tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any());

        CompletableFuture<Void> restore = service.restorePersistedRuntime();
        assertTrue(starting.await(10, TimeUnit.SECONDS));
        service.deleteDbCluster("c");
        release.countDown();

        assertThrows(CompletionException.class, restore::join);
        assertFalse(service.hasCluster("c"));
    }

    @Test
    void aClusterGoneDuringItsRestoreHasTheContainerStartedForItStopped() throws Exception {
        service.createDbCluster("c", null, "admin", "secret", false);
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockStarts(starting, release);

        CompletableFuture<Void> restore = service.restorePersistedRuntime();
        assertTrue(starting.await(10, TimeUnit.SECONDS));
        clusterStore.delete("us-east-1::c");
        release.countDown();
        restore.join();

        assertFalse(service.hasCluster("c"));
        verify(containers).stop(argThat(handle -> "container-2".equals(handle.getContainerId())));
    }

    @Test
    void aClusterReplacedDuringItsRestoreKeepsItsOwnRecord() throws Exception {
        service.createDbCluster("c", null, "admin", "secret", false);
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockStarts(starting, release);

        CompletableFuture<Void> restore = service.restorePersistedRuntime();
        assertTrue(starting.await(10, TimeUnit.SECONDS));
        DocDbCluster replacement = new DocDbCluster();
        replacement.setDbClusterIdentifier("c");
        replacement.setDbClusterResourceId("cluster-REPLACEMENT");
        replacement.setStatus("available");
        replacement.setContainerId("replacement-container");
        replacement.setMasterPassword("its-own");
        clusterStore.put("us-east-1::c", replacement);
        release.countDown();
        restore.join();

        DocDbCluster stored = service.getDbCluster("c");
        assertEquals("replacement-container", stored.getContainerId());
        assertEquals("its-own", stored.getMasterPassword());
        verify(containers).stop(argThat(handle -> "container-2".equals(handle.getContainerId())));
    }

    @Test
    void aVolumeGivenAtTheRestoreIsKeptEvenWhenTheStartFails() {
        DocDbCluster cluster = service.createDbCluster("c", null, "admin", "secret", false);
        cluster.setVolumeId(null);
        doThrow(new IllegalStateException("no such image: mongo:7.0"))
                .when(containers).tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any());
        clearInvocations(containers);

        assertThrows(CompletionException.class, () -> service.restorePersistedRuntime().join());

        String given = service.getDbCluster("c").getVolumeId();
        assertNotNull(given);
        verify(containers).tryStart(eq("c"), anyString(), anyString(), anyString(), anyString(), eq(given));
        startsContainers();
        service.restorePersistedRuntime().join();
        assertEquals(given, service.getDbCluster("c").getVolumeId());
    }

    @Test
    void aClusterThatCannotBeMarkedIsReportedWithoutStoppingStartupOrTheOthers() {
        service.createDbCluster("broken", null, "admin", "secret", false);
        service.createDbCluster("good", null, "admin", "secret", false);
        refuseMarking = "broken";
        clearInvocations(containers);

        CompletableFuture<Void> restore = service.restorePersistedRuntime();
        CompletionException failure = assertThrows(CompletionException.class, restore::join);

        assertTrue(failure.getCause().getMessage().contains("broken"), failure.getCause().getMessage());
        assertEquals("available", service.getDbCluster("good").getStatus());
        verify(containers).tryStart(eq("good"), anyString(), anyString(), anyString(), anyString(), any());
        verify(containers, never()).tryStart(eq("broken"), anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void finishingALeftoverDeleteDoesNotHoldUpStartup() {
        service.createDbCluster("gone", null, "admin", "secret", false).setStatus("deleting");
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return null;
        }).when(containers).stop(any());

        CompletableFuture<Void> restore = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> service.restorePersistedRuntime());
        release.countDown();
        restore.join();

        assertFalse(service.hasCluster("gone"));
    }

    @Test
    void aShutdownDuringTheRestoreLeavesTheClustersForTheNextStart() {
        service.createDbCluster("first", null, "admin", "secret", false);
        service.createDbInstance("first-1", "first", null, null, false);
        service.createDbCluster("second", null, "admin", "secret", false);
        service.createDbInstance("second-1", "second", null, null, false);
        clearInvocations(containers);
        doAnswer(inv -> {
            shuttingDown.set(true);
            throw new IllegalStateException("DocumentDB is shutting down");
        }).when(containers).tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any());

        service.restorePersistedRuntime().join();

        verify(containers, times(1)).tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any());
        for (String id : List.of("first", "second")) {
            assertEquals("maintenance", service.getDbCluster(id).getStatus());
            assertEquals("starting", service.getDbInstance(id + "-1").getStatus());
        }
    }

    @Test
    void aRestoreThatFailsOnceItsContainerHasStartedStopsThatContainer() {
        service.createDbCluster("c", null, "admin", "secret", false);
        service.createDbInstance("c-1", "c", null, null, false);
        refuseAvailableInstances.set(true);

        assertThrows(CompletionException.class, () -> service.restorePersistedRuntime().join());

        verify(containers).stop(argThat(handle -> "container-2".equals(handle.getContainerId())));
        assertNull(service.getDbCluster("c").getContainerId());
        assertEquals("failed", service.getDbInstance("c-1").getStatus());
    }

    @Test
    void anInstanceMovedToAnotherClusterDuringTheRestoreKeepsThatClustersEndpoint() throws Exception {
        service.createDbCluster("c", null, "admin", "secret", false);
        service.createDbInstance("c-1", "c", null, null, false);
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockStarts(starting, release);
        doReturn(new DocDbContainerHandle("container-d", "d", "localhost", 49999))
                .when(containers).tryStart(eq("d"), anyString(), anyString(), anyString(), anyString(), any());

        CompletableFuture<Void> restore = service.restorePersistedRuntime();
        assertTrue(starting.await(10, TimeUnit.SECONDS));
        service.createDbCluster("d", null, "admin", "secret", false);
        onInstanceRead = () -> {
            service.deleteDbInstance("c-1");
            service.createDbInstance("c-1", "d", null, null, false);
        };
        release.countDown();
        restore.join();

        DocDbInstance moved = service.getDbInstance("c-1");
        assertEquals("d", moved.getDbClusterIdentifier());
        assertEquals(49999, moved.getPort());
        assertEquals("available", moved.getStatus());
    }

    @Test
    void aDeleteAfterAFailedRestoreRemovesTheClusterAtOnce() {
        service.createDbCluster("c", null, "admin", "secret", false);
        doThrow(new IllegalStateException("no such image: mongo:7.0"))
                .when(containers).tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any());
        assertThrows(CompletionException.class, () -> service.restorePersistedRuntime().join());

        service.deleteDbCluster("c");

        assertFalse(service.hasCluster("c"));
    }

    @Test
    void aDeleteLeftDeletingWithNoRestoreRunningIsRetriedAtOnce() {
        DocDbCluster cluster = service.createDbCluster("c", null, "admin", "secret", false);
        cluster.setStatus("deleting");

        service.deleteDbCluster("c");

        assertFalse(service.hasCluster("c"));
        verify(containers).removeStorage(cluster.getVolumeId());
    }

    @Test
    void aClusterWhoseInstancesCannotBeMarkedLeavesLaterDeletesToRemoveItAtOnce() {
        service.createDbCluster("c", null, "admin", "secret", false);
        service.createDbInstance("c-1", "c", null, null, false);
        refuseInstance = "c-1:starting";
        clearInvocations(containers);

        assertThrows(CompletionException.class, () -> service.restorePersistedRuntime().join());
        service.deleteDbInstance("c-1");
        service.deleteDbCluster("c");

        assertFalse(service.hasCluster("c"));
        verify(containers, never()).tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void aClusterGoneDuringItsRestoreAndCreatedAgainIsDeletedAtOnce() throws Exception {
        service.createDbCluster("c", null, "admin", "secret", false);
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockStarts(starting, release);

        CompletableFuture<Void> restore = service.restorePersistedRuntime();
        assertTrue(starting.await(10, TimeUnit.SECONDS));
        clusterStore.delete("us-east-1::c");
        release.countDown();
        restore.join();
        startsContainers();
        service.createDbCluster("c", null, "admin", "secret", false);
        service.deleteDbCluster("c");

        assertFalse(service.hasCluster("c"));
    }

    @Test
    void aShutdownDuringTheRestoreLeavesLaterDeletesToRemoveTheClustersAtOnce() {
        service.createDbCluster("first", null, "admin", "secret", false);
        service.createDbCluster("second", null, "admin", "secret", false);
        doAnswer(inv -> {
            shuttingDown.set(true);
            throw new IllegalStateException("DocumentDB is shutting down");
        }).when(containers).tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any());

        service.restorePersistedRuntime().join();
        service.deleteDbCluster("first");
        service.deleteDbCluster("second");

        assertFalse(service.hasCluster("first"));
        assertFalse(service.hasCluster("second"));
    }

    @Test
    void aClusterGoneBeforeItsStartAndCreatedAgainIsDeletedAtOnce() throws Exception {
        service.createDbCluster("a", null, "admin", "secret", false);
        service.createDbCluster("b", null, "admin", "secret", false);
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> startedFirst = new CopyOnWriteArrayList<>();
        doAnswer(inv -> {
            startedFirst.add(inv.getArgument(0));
            starting.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            int n = started.incrementAndGet();
            return new DocDbContainerHandle("container-" + n, inv.getArgument(0), "localhost", 40000 + n);
        }).when(containers).tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any());

        CompletableFuture<Void> restore = service.restorePersistedRuntime();
        assertTrue(starting.await(10, TimeUnit.SECONDS));
        String other = "a".equals(startedFirst.getFirst()) ? "b" : "a";
        clusterStore.delete("us-east-1::" + other);
        release.countDown();
        restore.join();
        startsContainers();
        service.createDbCluster(other, null, "admin", "secret", false);
        service.deleteDbCluster(other);

        assertFalse(service.hasCluster(other));
    }

    @Test
    void aShutdownDuringTheLastClustersStartLeavesALaterDeleteToRemoveItAtOnce() {
        service.createDbCluster("only", null, "admin", "secret", false);
        doAnswer(inv -> {
            shuttingDown.set(true);
            throw new IllegalStateException("DocumentDB is shutting down");
        }).when(containers).tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any());

        service.restorePersistedRuntime().join();
        service.deleteDbCluster("only");

        assertFalse(service.hasCluster("only"));
    }

    @Test
    void aDeleteAfterTheRestoreRemovesTheClusterAtOnce() {
        service.createDbCluster("c", null, "admin", "secret", false);
        service.restorePersistedRuntime().join();

        service.deleteDbCluster("c");

        assertFalse(service.hasCluster("c"));
    }

    @Test
    void mockClustersAreLeftAsTheyAre() {
        when(docdbConfig.mock()).thenReturn(true);
        DocDbCluster cluster = service.createDbCluster("c", null, "admin", "secret", false);
        clearInvocations(containers);

        service.restorePersistedRuntime().join();

        assertNull(cluster.getMasterPassword());
        assertEquals("available", service.getDbCluster("c").getStatus());
        verify(containers, never()).tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void aDeleteThatCannotFinishAtStartupIsReportedWithoutStoppingTheOthers() {
        DocDbCluster gone = service.createDbCluster("gone", null, "admin", "secret", false);
        gone.setStatus("deleting");
        service.createDbCluster("good", null, "admin", "secret", false);
        doThrow(new IllegalStateException("Docker refused")).when(containers).stop(any());
        clearInvocations(containers);

        CompletionException failure = assertThrows(CompletionException.class,
                () -> service.restorePersistedRuntime().join());

        assertTrue(failure.getCause().getMessage().contains("gone"), failure.getCause().getMessage());
        assertEquals("available", service.getDbCluster("good").getStatus());
        verify(containers).tryStart(eq("good"), anyString(), anyString(), anyString(), anyString(), any());
        assertEquals("deleting", service.getDbCluster("gone").getStatus());
    }

    // Catches: a reset that forgets the clusters and leaves their containers and volumes behind.
    @Test
    void aResetRemovesEveryAccountsClustersBeforeTheWipe() {
        String arn = service.createDbCluster("orders", null, "admin", "secret", false).getDbClusterArn();
        service.createDbInstance("orders-1", "orders", null, null, false);
        storeForAnotherAccount("other");

        reset(() -> {
            verify(containers).removeClusterForReset(eq(DEFAULT_ACCOUNT), eq("us-east-1"), cluster("orders"));
            verify(containers).removeClusterForReset(eq("111111111111"), eq("eu-west-1"), cluster("other"));
            verify(containers).removeContainersForReset();
            assertTrue(service.listDbInstances(null).isEmpty());
            for (Executable change : List.<Executable>of(
                    () -> service.createDbCluster("late", null, "admin", "secret", false),
                    () -> service.deleteDbCluster("orders"),
                    () -> service.createDbClusterSnapshot("snap", "orders", null),
                    () -> service.deleteDbClusterSnapshot("snap"),
                    () -> service.modifyDbCluster("orders", null, true),
                    () -> service.createDbInstance("orders-2", "orders", null, null, false),
                    () -> service.modifyDbInstance("orders-1", null, true),
                    () -> service.deleteDbInstance("orders-1"),
                    () -> service.addTagsToResource(arn, Map.of("team", "data")),
                    () -> service.removeTagsFromResource(arn, List.of("team")))) {
                assertEquals("ServiceUnavailable", assertThrows(AwsException.class, change).getErrorCode());
            }
        });

        assertFalse(service.hasCluster("orders"));
        assertEquals("available", service.createDbCluster("orders", null, "admin", "secret", false).getStatus());
    }

    // Catches: a cluster forgotten although its container or its volume is still there.
    @Test
    void aClusterThatCannotBeRemovedFailsTheResetAndStaysForTheNextOne() {
        service.createDbCluster("gone", null, "admin", "secret", false);
        service.createDbCluster("stuck", null, "admin", "secret", false);
        service.createDbInstance("stuck-1", "stuck", null, null, false);
        doThrow(new IllegalStateException("volume in use")).doNothing()
                .when(containers).removeClusterForReset(any(), any(), cluster("stuck"));

        assertThrows(IllegalStateException.class, () -> reset(() -> fail("the storage is kept")));

        assertFalse(service.hasCluster("gone"));
        assertEquals(List.of("stuck-1"), service.getDbCluster("stuck").getDbClusterMembers());
        assertTrue(service.hasInstance("stuck-1"));
        reset(() -> { });
        verify(containers, times(1)).removeClusterForReset(any(), any(), cluster("gone"));
        verify(containers, times(2)).removeClusterForReset(any(), any(), cluster("stuck"));
        assertFalse(service.hasCluster("stuck"));
    }

    // Catches: a cluster the restore brings up after the reset has looked for what there is to remove.
    @Test
    void aResetIsRefusedWhileClustersAreStillRestored() throws Exception {
        service.gate = new ResetGate("DocumentDB", Duration.ofMillis(50));
        service.createDbCluster("first", null, "admin", "secret", false);
        service.createDbCluster("second", null, "admin", "secret", false);
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        blockStarts(starting, release);
        CompletableFuture<Void> restore = service.restorePersistedRuntime();
        assertTrue(starting.await(10, TimeUnit.SECONDS));

        assertEquals("ServiceUnavailable", assertThrows(AwsException.class,
                () -> reset(() -> fail("the storage is kept"))).getErrorCode());
        verify(containers, never()).removeClusterForReset(any(), any(), any());
        release.countDown();
        restore.join();
        reset(() -> { });

        verify(containers, times(2)).removeClusterForReset(any(), any(), any());
        assertFalse(service.hasCluster("first"));
    }

    @Test
    void aResetLooksForNoContainersOfMockClusters() {
        when(docdbConfig.mock()).thenReturn(true);
        service.createDbCluster("c", null, "admin", "secret", false);

        reset(() -> { });

        verify(containers, never()).removeClusterForReset(any(), any(), any());
        assertFalse(service.hasCluster("c"));
    }

    // Catches: a purge that takes another account's clusters, or a create of the closed account that comes after it.
    @Test
    void aPurgeRemovesTheAccountsClustersAndRefusesNewOnesUntilAReset() {
        service.createDbCluster("first", null, "admin", "secret", false);
        service.createDbCluster("second", null, "admin", "secret", false);
        storeForAnotherAccount("other");
        doThrow(new IllegalStateException("daemon busy")).doNothing()
                .when(containers).removeCluster(any(), any(), cluster("first"));

        assertThrows(IllegalStateException.class, () -> service.purgeAccount(DEFAULT_ACCOUNT));
        assertTrue(service.hasCluster("first"), "the next purge finds it by its record");
        service.purgeAccount(DEFAULT_ACCOUNT);

        verify(containers, times(2)).removeCluster(DEFAULT_ACCOUNT, "us-east-1", service.getDbCluster("first"));
        verify(containers, times(2)).removeCluster(DEFAULT_ACCOUNT, "us-east-1", service.getDbCluster("second"));
        verify(containers, never()).removeCluster(any(), any(), cluster("other"));
        assertEquals("AccessDeniedException", assertThrows(AwsException.class,
                () -> service.createDbCluster("late", null, "admin", "secret", false)).getErrorCode());
        reset(() -> { });
        assertEquals("available", service.createDbCluster("late", null, "admin", "secret", false).getStatus());
    }

    private void storeForAnotherAccount(String id) {
        DocDbCluster other = new DocDbCluster();
        other.setDbClusterIdentifier(id);
        AccountAwareStorageBackend.putInAccount(clusterStore, "111111111111", "eu-west-1::" + id, other);
    }

    private static DocDbCluster cluster(String id) {
        return argThat(cluster -> cluster != null && id.equals(cluster.getDbClusterIdentifier()));
    }

    /** Resets the state, with {@code atTheWipe} run before the storage goes. */
    private void reset(Runnable atTheWipe) {
        StorageFactory factory = mock(StorageFactory.class);
        doAnswer(wipe -> {
            atTheWipe.run();
            clusterStore.clear();
            return null;
        }).when(factory).clearAll(anySet());
        StateResets.reset(factory, service);
    }

    /** Each start gives a container of its own, numbered in start order, its port after it. */
    private void startsContainers() {
        doAnswer(inv -> {
            int n = started.incrementAndGet();
            return new DocDbContainerHandle("container-" + n, inv.getArgument(0), "localhost", 40000 + n);
        }).when(containers).tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any());
    }

    /** Starts that signal {@code starting} and wait for {@code release} before giving their container. */
    private void blockStarts(CountDownLatch starting, CountDownLatch release) {
        doAnswer(inv -> {
            starting.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            int n = started.incrementAndGet();
            return new DocDbContainerHandle("container-" + n, inv.getArgument(0), "localhost", 40000 + n);
        }).when(containers).tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any());
    }

    /** The cluster store, which a test can have refuse to mark a cluster for the restore. */
    private final class ClusterStore extends InMemoryStorage<String, DocDbCluster> {
        @Override
        public synchronized void put(String key, DocDbCluster value) {
            if ("maintenance".equals(value.getStatus()) && value.getDbClusterIdentifier().equals(refuseMarking)) {
                throw new IllegalStateException("the cluster store refused the write");
            }
            super.put(key, value);
        }
    }

    /** The instance store, which a test can refuse writes to or act inside a read of. */
    private final class InstanceStore extends InMemoryStorage<String, DocDbInstance> {
        @Override
        public synchronized void put(String key, DocDbInstance value) {
            if ((value.getDbInstanceIdentifier() + ":" + value.getStatus()).equals(refuseInstance)) {
                refuseInstance = null;
                throw new IllegalStateException("the instance store refused the write");
            }
            if (refuseAvailableInstances.get() && "available".equals(value.getStatus())) {
                throw new IllegalStateException("the instance store refused the write");
            }
            super.put(key, value);
        }

        @Override
        public Optional<DocDbInstance> get(String key) {
            Runnable hook = onInstanceRead;
            if (hook != null && key.endsWith("::c-1")) {
                onInstanceRead = null;
                hook.run();
            }
            return super.get(key);
        }
    }
}
