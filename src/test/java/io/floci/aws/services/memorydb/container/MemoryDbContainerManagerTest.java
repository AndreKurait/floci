package io.floci.aws.services.memorydb.container;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.memorydb.model.Cluster;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.SideBySideStops;
import io.floci.aws.testutil.LogCapture;
import io.floci.aws.testutil.SharedDaemon;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class MemoryDbContainerManagerTest {

    @Test
    void failedStartPreservesTheCleanupAwareLifecycleFailure() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        RuntimeException failure = new RuntimeException("backend start denied");
        when(lifecycle.createAndStartEphemeral(any())).thenThrow(failure);
        MemoryDbContainerManager manager = newManager(lifecycle);

        assertSame(failure, assertThrows(RuntimeException.class,
                () -> manager.start("cache", "valkey/valkey:8")));
    }

    @Test
    void stoppingBackendReclaimsImageDeclaredAnonymousVolumes() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        MemoryDbContainerManager manager = newManager(lifecycle);
        MemoryDbContainerHandle handle = new MemoryDbContainerHandle("owned-cid", "cache", "localhost", 6379);

        manager.stop(handle);

        verify(lifecycle).stopAndRemoveStrict("owned-cid", null, 5, true);
    }

    @Test
    void shutdownRejectsNewBackendStarts() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        MemoryDbContainerManager manager = newManager(lifecycle);

        manager.stopAll();

        assertThrows(IllegalStateException.class, () -> manager.start("late", "valkey/valkey:8"));
        verify(lifecycle, Mockito.never()).createAndStartEphemeral(any());
    }

    @Test
    void shutdownWaitsForAdmittedCreateAndRemovesItsLateBackend() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        CountDownLatch shutdownStarted = new CountDownLatch(1);
        try (ServerSocket backend = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Void> responder = startPongResponder(backend, 1);
            ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
            when(lifecycle.createAndStartEphemeral(any())).thenAnswer(inv -> {
                entered.countDown();
                assertTrue(finish.await(5, TimeUnit.SECONDS));
                return new ContainerLifecycleManager.ContainerInfo("late-cid",
                        Map.of(6379, new ContainerLifecycleManager.EndpointInfo(
                                "127.0.0.1", backend.getLocalPort())));
            });
            MemoryDbContainerManager manager = newManager(lifecycle);
            CompletableFuture<MemoryDbContainerHandle> starting =
                    CompletableFuture.supplyAsync(() -> manager.start("late", "valkey/valkey:8"));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            CompletableFuture<Void> shutdown = CompletableFuture.runAsync(() -> {
                shutdownStarted.countDown();
                manager.stopAll();
            });
            try {
                assertTrue(shutdownStarted.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> shutdown.get(1, TimeUnit.SECONDS));
            } finally {
                finish.countDown();
                assertThrows(ExecutionException.class, () -> starting.get(5, TimeUnit.SECONDS));
                shutdown.get(5, TimeUnit.SECONDS);
                responder.get(5, TimeUnit.SECONDS);
            }
            verify(lifecycle).stopAndRemoveStrict("late-cid", null, 5, true);
        }
    }

    @Test
    void stopByClusterNameRemovesByDeterministicNameWhenNothingRegistered() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        MemoryDbContainerManager manager = newManager(lifecycleManager);

        // No container was ever registered for this name (e.g. it failed before registration).
        // Rollback still looks under the deterministic name, but removes only a container whose labels
        // show this Floci created it, by its inspected ID.
        when(lifecycleManager.ownContainerId(eq("floci-aws-memorydb-my-cluster"), any()))
                .thenReturn(Optional.of("left-id"));
        manager.stopByClusterName("my-cluster");

        verify(lifecycleManager).removeIfExistsStrict("left-id", true);
        verify(lifecycleManager, times(1)).removeIfExistsStrict(anyString(), anyBoolean());
    }

    /** The backend's data volume is mounted only when this Floci created it (with owner labels on a new one). */
    @Test
    void aBackendWithAVolumeMountsOnlyAVolumeFlociCreated() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.createAndStartEphemeral(any())).thenThrow(new IllegalStateException("stop once the spec is built"));
        MemoryDbContainerManager manager = newManager(lifecycle);

        assertThrows(IllegalStateException.class, () -> manager.start("cache", "valkey/valkey:8", "vol-1",
                "000000000000", "us-east-1", "cache"));

        verify(lifecycle).ensureOwnedVolume(eq("floci-aws-memorydb-vol-1"), any());
        verify(lifecycle, Mockito.never()).ensureVolume(anyString());
    }

    @Test
    void startRefusesANameHeldByAContainerFlociDidNotCreate() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        doThrow(new IllegalStateException("name held by a container Floci did not create")).when(lifecycle)
                .removeIfFlociCreatedExistsStrict(eq("floci-aws-memorydb-cache"), eq(true), any());
        MemoryDbContainerManager manager = newManager(lifecycle);

        assertThrows(IllegalStateException.class, () -> manager.start("cache", "valkey/valkey:8"));

        verify(lifecycle, Mockito.never()).removeIfExistsStrict(anyString(), anyBoolean());
        verify(lifecycle, Mockito.never()).createAndStartEphemeral(any());
    }

    @Test
    void tryStartReportsUnavailableInsteadOfThrowingWhenNoDockerDaemonIsReachable() {
        // Floci running inside Docker without a mounted daemon socket: the MemoryDB control
        // plane must keep working, so the failure is reported rather than propagated.
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStartEphemeral(any()))
                .thenThrow(new RuntimeException("java.net.SocketException: No such file or directory"));
        when(lifecycleManager.isDockerReachable()).thenReturn(false);

        MemoryDbContainerManager manager = newManager(lifecycleManager);

        for (int attempt = 0; attempt < 3; attempt++) {
            assertNull(manager.tryStart("cluster1", "valkey/valkey:8"),
                    "attempt " + attempt + " should report unavailable");
        }
        assertFalse(manager.isDockerReachable());
    }

    @Test
    void tryStartPropagatesFailuresRaisedWhileTheDaemonIsReachable() {
        // A reachable daemon that cannot start the container is a genuine failure, not a
        // degraded mode: CreateCluster must still surface it.
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStartEphemeral(any()))
                .thenThrow(new RuntimeException("no such image: valkey/valkey:8"));
        when(lifecycleManager.isDockerReachable()).thenReturn(true);

        MemoryDbContainerManager manager = newManager(lifecycleManager);

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> manager.tryStart("cluster1", "valkey/valkey:8"));
        assertEquals("no such image: valkey/valkey:8", failure.getMessage());
    }

    @Test
    void tryStartReturnsTheHandleOnceADaemonIsReachable() throws Exception {
        // Real loopback socket standing in for the backend container's Redis port, so the
        // manager's PING/PONG readiness probe succeeds without a real container.
        try (ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Void> responder = startPongResponder(serverSocket, 1);
            ContainerLifecycleManager lifecycleManager = lifecycleAnswering(serverSocket);
            MemoryDbContainerManager manager = newManager(lifecycleManager);

            MemoryDbContainerHandle handle = manager.tryStart("cluster1", "valkey/valkey:8");

            assertEquals("container-id", handle.getContainerId());
            assertEquals(serverSocket.getLocalPort(), handle.getPort());
            Mockito.doThrow(new RuntimeException("cleanup rejected")).doNothing()
                    .when(lifecycleManager).stopAndRemoveStrict("container-id", null, 5, true);
            assertThrows(RuntimeException.class, () -> manager.stop(handle));
            manager.stopAll();
            manager.stopAll();
            verify(lifecycleManager, Mockito.times(2)).stopAndRemoveStrict("container-id", null, 5, true);
            responder.get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * DeleteCluster stops the backend through a handle it builds from the stored cluster, not the registered one. The
     * registration goes all the same, and its engine-log poller with it, so neither the shutdown sweep nor a later
     * rollback by name stops the removed container again.
     */
    @Test
    void aStopThroughAFreshHandleRetiresTheRegisteredBackendAndItsLogPoller() throws Exception {
        try (ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Void> responder = startPongResponder(serverSocket, 1);
            ContainerLifecycleManager lifecycle = lifecycleAnswering(serverSocket);
            Closeable poller = mock(Closeable.class);
            MemoryDbContainerManager manager = newManager(containers(builder()), lifecycle, polling(poller));
            MemoryDbContainerHandle started = manager.tryStart("cluster1", "valkey/valkey:8");
            responder.get(5, TimeUnit.SECONDS);

            manager.stop(new MemoryDbContainerHandle(started.getContainerId(), "cluster1", started.getHost(),
                    started.getPort()));
            manager.stopAll();
            manager.stopByClusterName("cluster1");

            verify(lifecycle, times(1)).stopAndRemoveStrict(eq("container-id"), any(), anyInt(), anyBoolean());
            verify(lifecycle).stopAndRemoveStrict("container-id", poller, 5, true);
        }
    }

    @Test
    void aFailedStopThroughAFreshHandleLeavesTheBackendForTheShutdownSweep() throws Exception {
        try (ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Void> responder = startPongResponder(serverSocket, 1);
            ContainerLifecycleManager lifecycle = lifecycleAnswering(serverSocket);
            Closeable poller = mock(Closeable.class);
            MemoryDbContainerManager manager = newManager(containers(builder()), lifecycle, polling(poller));
            MemoryDbContainerHandle started = manager.tryStart("cluster1", "valkey/valkey:8");
            responder.get(5, TimeUnit.SECONDS);
            doThrow(new RuntimeException("cleanup rejected")).doNothing()
                    .when(lifecycle).stopAndRemoveStrict("container-id", poller, 5, true);

            assertThrows(RuntimeException.class, () -> manager.stop(new MemoryDbContainerHandle(
                    started.getContainerId(), "cluster1", started.getHost(), started.getPort())));
            manager.stopAll();

            verify(lifecycle, times(2)).stopAndRemoveStrict("container-id", poller, 5, true);
        }
    }

    @Test
    void aStopOfAnotherContainerLeavesTheRegisteredBackendInPlace() throws Exception {
        try (ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Void> responder = startPongResponder(serverSocket, 1);
            ContainerLifecycleManager lifecycle = lifecycleAnswering(serverSocket);
            Closeable poller = mock(Closeable.class);
            MemoryDbContainerManager manager = newManager(containers(builder()), lifecycle, polling(poller));
            manager.tryStart("cluster1", "valkey/valkey:8");
            responder.get(5, TimeUnit.SECONDS);

            manager.stop(new MemoryDbContainerHandle("earlier-id", "cluster1", "127.0.0.1", 6379));
            manager.stopAll();

            verify(lifecycle).stopAndRemoveStrict("earlier-id", null, 5, true);
            verify(lifecycle).stopAndRemoveStrict("container-id", poller, 5, true);
        }
    }

    // Catches: a cluster taken for removed while its container or its volume is still there.
    @Test
    void removingAClusterThrowsWhileItsContainerOrVolumeStays() throws Exception {
        try (ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Void> responder = startPongResponder(serverSocket, 1);
            ContainerLifecycleManager lifecycle = lifecycleAnswering(serverSocket);
            MemoryDbContainerManager manager = removingVolumes(lifecycle);
            manager.start(IDENTITY, "valkey/valkey:8", null, "000000000000", "us-east-1", "cluster1");
            responder.get(5, TimeUnit.SECONDS);
            Mockito.clearInvocations(lifecycle);
            doThrow(new IllegalStateException("daemon busy")).doNothing()
                    .when(lifecycle).stopAndRemoveStrict(eq("container-id"), any(), eq(5), eq(true));
            doThrow(new IllegalStateException("volume in use")).doNothing()
                    .when(lifecycle).removeOwnedVolumeStrict("floci-aws-memorydb-vol-1");
            // One an earlier run left under the cluster's name goes too, by its ID.
            when(lifecycle.ownContainerId(eq("floci-aws-memorydb-cluster1"), any())).thenReturn(Optional.of("left-id"));
            Cluster cluster = cluster("container-id");

            assertThrows(IllegalStateException.class, () -> remove(manager, cluster));
            verify(lifecycle, never()).removeOwnedVolumeStrict(anyString());
            assertThrows(IllegalStateException.class, () -> remove(manager, cluster));
            remove(manager, cluster);

            verify(lifecycle, times(2)).removeOwnedVolumeStrict("floci-aws-memorydb-vol-1");
            verify(lifecycle, times(2)).removeIfExistsStrict("left-id", true);
        }
    }

    // Catches: a delete, a reset or the rollback of a refused start that another Floci's container under the cluster's
    // name fails for good, or that removes that container.
    @Test
    void anotherFlocisContainerUnderTheClustersNameStaysAndHoldsNothingUp() {
        String name = "floci-aws-memorydb-cluster1";
        DockerClient docker = SharedDaemon.holdingAnotherFlocis(name, "memorydb");
        MemoryDbContainerManager manager = removingVolumes(SharedDaemon.lifecycleOn(docker));
        Cluster cluster = cluster(null);

        SharedDaemon.assertLeavesAlone(docker, name, () -> remove(manager, cluster));
        SharedDaemon.assertLeavesAlone(docker, name,
                () -> manager.removeClusterForReset(IDENTITY, "000000000000", "us-east-1", cluster));
        SharedDaemon.assertLeavesAlone(docker, name,
                () -> manager.stopByClusterName(IDENTITY, "000000000000", "us-east-1", "cluster1"));

        // The delete and the reset each went on to the cluster's volume, asking once whether it stays and once at its
        // removal.
        verify(docker, times(4)).inspectVolumeCmd("floci-aws-memorydb-vol-1");
    }

    // Catches: a container of this process given up for want of Docker, or a reset that fails for one that is not.
    @Test
    void aResetGivesUpOnlyWhatThisProcessDoesNotRunAndRemovesTheRest() throws Exception {
        try (ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Void> responder = startPongResponder(serverSocket, 1);
            ContainerLifecycleManager lifecycle = lifecycleAnswering(serverSocket);
            MemoryDbContainerManager manager = removingVolumes(lifecycle);
            manager.start(IDENTITY, "valkey/valkey:8", null, "000000000000", "us-east-1", "cluster1");
            responder.get(5, TimeUnit.SECONDS);
            when(lifecycle.givesUpForReset(anyString(), eq(false))).thenReturn(true);
            doThrow(new IllegalStateException("daemon busy")).doNothing()
                    .when(lifecycle).stopAndRemoveStrict(eq("container-id"), any(), eq(5), eq(true));

            manager.removeClusterForReset("000000000000-us-east-1-earlier", "000000000000", "us-east-1",
                    cluster("of-an-earlier-run"));
            verify(lifecycle, never()).stopAndRemoveStrict(anyString(), any(), anyInt(), anyBoolean());
            verify(lifecycle, never()).removeOwnedVolumeStrict(anyString());

            assertThrows(IllegalStateException.class, () -> manager.removeClusterForReset(IDENTITY, "000000000000",
                    "us-east-1", cluster("container-id")));
            manager.removeContainersForReset();
            manager.removeContainersForReset();
            verify(lifecycle, times(2)).stopAndRemoveStrict(eq("container-id"), any(), eq(5), eq(true));
        }
    }

    // Catches: a purge that never finishes for a cluster made without a container where there is no Docker.
    @Test
    void aClusterMadeWithoutDockerGoesWithAWarningNamingItsVolume() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        MemoryDbContainerManager manager = removingVolumes(lifecycle);

        assertEquals(List.of("No Docker daemon answers, so the volume floci-aws-memorydb-vol-1 was not looked for."
                        + " If it exists, remove it yourself: docker volume rm floci-aws-memorydb-vol-1"),
                LogCapture.formattedFromThisThread(ContainerStorageHelper.class,
                        () -> remove(manager, cluster(null))));
        verify(lifecycle, never()).removeOwnedVolumeStrict(anyString());

        when(lifecycle.isDockerReachable()).thenReturn(true);
        remove(manager, cluster(null));
        verify(lifecycle).removeOwnedVolumeStrict("floci-aws-memorydb-vol-1");
    }

    private static final String IDENTITY = "000000000000-us-east-1-cluster1";

    private static void remove(MemoryDbContainerManager manager, Cluster cluster) {
        manager.removeCluster(IDENTITY, "000000000000", "us-east-1", cluster);
    }

    private static Cluster cluster(String containerId) {
        Cluster cluster = new Cluster();
        cluster.setName("cluster1");
        cluster.setContainerId(containerId);
        cluster.setVolumeId("vol-1");
        return cluster;
    }

    /** A manager whose storage policy removes a cluster's volume with it. */
    private static MemoryDbContainerManager removingVolumes(ContainerLifecycleManager lifecycle) {
        EmulatorConfig config = mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.storage().hostPersistentPath()).thenReturn(null);
        when(config.storage().mode()).thenReturn("memory");
        when(config.services().memorydb().containerMemoryMb()).thenReturn(Optional.empty());
        when(config.services().memorydb().containerCpuUnits()).thenReturn(Optional.empty());
        return new MemoryDbContainerManager(containers(builder()), lifecycle, polling(mock(Closeable.class)),
                mock(ContainerDetector.class), config, new RegionResolver("us-east-1", "000000000000"),
                mock(BackendNetworks.class));
    }

    /** A log streamer whose engine-log poller for every container is {@code poller}. */
    private static ContainerLogStreamer polling(Closeable poller) {
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        when(logStreamer.attachPolled(any(), any(), any(), any(), any())).thenReturn(poller);
        return logStreamer;
    }

    @Test
    void startLabelsContainerWithResourceIdentity() throws Exception {
        try (ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Void> responder = startPongResponder(serverSocket, 1);
            ContainerBuilder.Builder builder = builder();
            MemoryDbContainerManager manager = newManager(containers(builder), lifecycleAnswering(serverSocket),
                    mock(ContainerLogStreamer.class));

            manager.start("cluster1", "valkey/valkey:8");

            verify(builder).withLabels(Map.of(
                    "io.floci", "aws",
                    "io.floci.service", "memorydb",
                    "io.floci.resource-id", "cluster1",
                    "io.floci.account", "000000000000",
                    "io.floci.region", "us-east-1",
                    // ownerIdentity of the test config: no resource namespace, floci.port 0
                    "io.floci.owner", "0"));
            responder.get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * In host-path mode the bind source names a directory on the Docker host: Floci creates it only
     * when it runs there, and inside a container leaves it to the daemon, as the other data planes do.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void hostPathModeCreatesTheBindSourceOnlyOnTheDockerHost(boolean inContainer, @TempDir Path directory)
            throws Exception {
        Path bindSource = directory.resolve("floci-data").resolve("memorydb").resolve("vol-1");
        try (ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Void> responder = startPongResponder(serverSocket, 1);
            ContainerBuilder.Builder builder = builder();
            ContainerDetector containerDetector = mock(ContainerDetector.class);
            when(containerDetector.isRunningInContainer()).thenReturn(inContainer);
            MemoryDbContainerManager manager = newManager(containers(builder), lifecycleAnswering(serverSocket),
                    mock(ContainerLogStreamer.class), containerDetector, directory.resolve("floci-data").toString());

            manager.start("cluster1", "valkey/valkey:8", "vol-1", "000000000000", "us-east-1");

            verify(builder).withBind(bindSource.toString(), "/data");
            assertEquals(!inContainer, Files.isDirectory(bindSource));
            responder.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void logicalDefaultNamesKeepLogsAndContainersWhileRuntimeKeysStayScoped() throws Exception {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        ContainerBuilder.Builder builder = builder();
        ContainerLogStreamer logs = mock(ContainerLogStreamer.class);
        when(logs.generateLogStreamName(anyString())).thenReturn("engine");
        MemoryDbContainerManager manager = newManager(containers(builder), lifecycle, logs);
        SideBySideStops stops = new SideBySideStops(3);
        String defaultIdentity = "000000000000-us-east-1-cache";
        String collisionIdentity = "000000000000-us-east-1-111111111111-eu-west-1-same";
        String foreignIdentity = "111111111111-eu-west-1-same";
        try (ServerSocket backend = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Void> responder = startPongResponder(backend, 3);
            when(lifecycle.createAndStartEphemeral(any())).thenReturn(
                    new ContainerLifecycleManager.ContainerInfo("default-cid", Map.of(6379,
                            new ContainerLifecycleManager.EndpointInfo("127.0.0.1", backend.getLocalPort()))),
                    new ContainerLifecycleManager.ContainerInfo("collision-cid", Map.of(6379,
                            new ContainerLifecycleManager.EndpointInfo("127.0.0.1", backend.getLocalPort()))),
                    new ContainerLifecycleManager.ContainerInfo("foreign-cid", Map.of(6379,
                            new ContainerLifecycleManager.EndpointInfo("127.0.0.1", backend.getLocalPort()))));
            try {
                MemoryDbContainerHandle first = manager.tryStart(defaultIdentity, "valkey/valkey:8", null,
                        "000000000000", "us-east-1", "cache");
                MemoryDbContainerHandle collision = manager.tryStart(collisionIdentity, "valkey/valkey:8", null,
                        "000000000000", "us-east-1", "111111111111-eu-west-1-same");
                MemoryDbContainerHandle foreign = manager.tryStart(foreignIdentity, "valkey/valkey:8", null,
                        "111111111111", "eu-west-1", "same");
                assertEquals(defaultIdentity, first.getClusterName());
                assertEquals(collisionIdentity, collision.getClusterName());
                assertEquals(foreignIdentity, foreign.getClusterName());
                ArgumentCaptor<String> names = ArgumentCaptor.forClass(String.class);
                verify(builder, times(3)).withName(names.capture());
                assertEquals(List.of("floci-aws-memorydb-cache",
                        "floci-aws-memorydb-111111111111-eu-west-1-same",
                        "floci-aws-memorydb-111111111111_eu-west-1_same"), names.getAllValues());
                verify(logs).attachPolled("default-cid", "/aws/memorydb/cluster/cache/engine-log", "engine",
                        "us-east-1", "memorydb:" + defaultIdentity);
                verify(logs).attachPolled("collision-cid",
                        "/aws/memorydb/cluster/111111111111-eu-west-1-same/engine-log", "engine",
                        "us-east-1", "memorydb:" + collisionIdentity);
                verify(logs).attachPolled("foreign-cid",
                        "/aws/memorydb/cluster/111111111111-eu-west-1-same/engine-log", "engine",
                        "eu-west-1", "memorydb:" + foreignIdentity);
                responder.get(5, TimeUnit.SECONDS);
            } finally {
                backend.close();
                doAnswer(stops).when(lifecycle).stopAndRemoveStrict(any(), any(), anyInt(), anyBoolean());
                manager.stopAll();
            }
        }
        stops.assertBegunTogether();
        verify(lifecycle).stopAndRemoveStrict("default-cid", null, 5, true);
        verify(lifecycle).stopAndRemoveStrict("collision-cid", null, 5, true);
        verify(lifecycle).stopAndRemoveStrict("foreign-cid", null, 5, true);
    }

    @Test
    void failedCreationRollbackUsesTheSameDefaultAndForeignContainerNames() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        RuntimeException failure = new IllegalStateException("creation failed before registration");
        when(lifecycle.createAndStartEphemeral(any())).thenThrow(failure);
        MemoryDbContainerManager manager = newManager(containers(builder()), lifecycle,
                mock(ContainerLogStreamer.class));
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> manager.start("000000000000-us-east-1-cache", "valkey/valkey:8", null,
                        "000000000000", "us-east-1", "cache")));
        manager.stopByClusterName("000000000000-us-east-1-cache", "000000000000", "us-east-1", "cache");
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> manager.start("111111111111-eu-west-1-cache", "valkey/valkey:8", null,
                        "111111111111", "eu-west-1", "cache")));
        manager.stopByClusterName("111111111111-eu-west-1-cache", "111111111111", "eu-west-1", "cache");
        for (String name : List.of("floci-aws-memorydb-cache", "floci-aws-memorydb-111111111111_eu-west-1_cache")) {
            verify(lifecycle).removeIfFlociCreatedExistsStrict(eq(name), eq(true), any());
            verify(lifecycle).ownContainerId(eq(name), any());
        }
        verify(lifecycle, Mockito.never()).removeIfExistsStrict(anyString(), anyBoolean());
    }

    /**
     * A container that exited before its port binding was read is handed another server's address, and that
     * server answers the readiness probe. Its answer must not make the start a success.
     */
    @Test
    void aStartIsNotReadyOnTheAnswerOfAnotherServerWhenItsContainerHasExited() throws Exception {
        try (ServerSocket other = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            startPongResponder(other, 1);
            ContainerLifecycleManager lifecycle = lifecycleAnswering(other);
            when(lifecycle.probeContainer("container-id")).thenReturn(ContainerLiveness.NOT_RUNNING);
            MemoryDbContainerManager manager = newManager(lifecycle);

            RuntimeException failure = assertThrows(RuntimeException.class,
                    () -> manager.start("cluster1", "valkey/valkey:8"));

            assertTrue(failure.getMessage().contains("exited before it was ready"), failure.getMessage());
        }
    }

    @Test
    void aStartOnARunningContainerThatAnswersIsReady() throws Exception {
        try (ServerSocket backend = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            startPongResponder(backend, 1);
            ContainerLifecycleManager lifecycle = lifecycleAnswering(backend);
            when(lifecycle.probeContainer("container-id")).thenReturn(ContainerLiveness.RUNNING);
            MemoryDbContainerManager manager = newManager(lifecycle);

            MemoryDbContainerHandle handle = manager.start("cluster1", "valkey/valkey:8");

            assertEquals(backend.getLocalPort(), handle.getPort());
            verify(lifecycle, Mockito.atLeastOnce()).probeContainer("container-id");
        }
    }

    private static CompletableFuture<Void> startPongResponder(ServerSocket backend, int connections) {
        CompletableFuture<Void> completed = new CompletableFuture<>();
        Thread responder = new Thread(() -> {
            try {
                for (int i = 0; i < connections; i++) {
                    try (Socket socket = backend.accept()) {
                        socket.setSoTimeout(5000);
                        socket.getInputStream().read(new byte[64]);
                        socket.getOutputStream().write("+PONG\r\n".getBytes(StandardCharsets.UTF_8));
                        socket.getOutputStream().flush();
                    }
                }
                completed.complete(null);
            } catch (IOException e) {
                completed.completeExceptionally(e);
            }
        });
        responder.setDaemon(true);
        responder.start();
        return completed;
    }

    /** A lifecycle whose one backend, {@code container-id}, answers on {@code backend}'s port. */
    private static ContainerLifecycleManager lifecycleAnswering(ServerSocket backend) {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.createAndStartEphemeral(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(6379, new ContainerLifecycleManager.EndpointInfo(
                        "127.0.0.1", backend.getLocalPort()))));
        return lifecycle;
    }

    /** A container builder that returns itself from every call and builds a spec of {@code test-image}. */
    private static ContainerBuilder.Builder builder() {
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        return builder;
    }

    private static ContainerBuilder containers(ContainerBuilder.Builder builder) {
        ContainerBuilder containers = mock(ContainerBuilder.class);
        when(containers.newContainer(anyString())).thenReturn(builder);
        return containers;
    }

    @Test
    void removingStorageRemovesTheVolumeOnlyWhenThisFlociCreatedIt() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        EmulatorConfig config = mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.storage().hostPersistentPath()).thenReturn(null);
        when(config.storage().mode()).thenReturn("memory");
        MemoryDbContainerManager manager = new MemoryDbContainerManager(containers(builder()), lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"), mock(BackendNetworks.class));

        manager.removeStorage("cluster1", "vol-1");

        verify(lifecycle).removeOwnedVolumeStrict(
                ContainerStorageHelper.resourceName(config, "memorydb", "vol-1", "cluster1"));
        verify(lifecycle, never()).removeVolumeStrict(anyString());
    }

    private MemoryDbContainerManager newManager(ContainerLifecycleManager lifecycleManager) {
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");

        return newManager(containers(builder()), lifecycleManager, logStreamer);
    }

    private MemoryDbContainerManager newManager(ContainerBuilder containerBuilder,
                                                ContainerLifecycleManager lifecycleManager,
                                                ContainerLogStreamer logStreamer) {
        return newManager(containerBuilder, lifecycleManager, logStreamer, mock(ContainerDetector.class), null);
    }

    /** As above, where Floci runs as {@code containerDetector} says, with {@code hostPersistentPath} as its storage's. */
    private MemoryDbContainerManager newManager(ContainerBuilder containerBuilder,
                                                ContainerLifecycleManager lifecycleManager,
                                                ContainerLogStreamer logStreamer,
                                                ContainerDetector containerDetector, String hostPersistentPath) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.MemoryDbServiceConfig memorydb = mock(EmulatorConfig.MemoryDbServiceConfig.class);
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);
        when(config.services()).thenReturn(services);
        when(services.memorydb()).thenReturn(memorydb);
        when(memorydb.dockerNetwork()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(storage);
        when(storage.hostPersistentPath()).thenReturn(hostPersistentPath);

        return new MemoryDbContainerManager(containerBuilder, lifecycleManager, logStreamer,
                containerDetector, config, new RegionResolver("us-east-1", "000000000000"),
                mock(BackendNetworks.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void configuredLimitsAreCarriedAndUnsetOnesKeepTheDaemonDefault(boolean bounded) {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.MemoryDbServiceConfig limits = mock(EmulatorConfig.MemoryDbServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.memorydb()).thenReturn(limits);
        when(limits.dockerNetwork()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        MemoryDbContainerManager manager = new MemoryDbContainerManager(containerBuilder, lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"), mock(BackendNetworks.class));
        when(limits.containerMemoryMb()).thenReturn(bounded ? Optional.of(384) : Optional.empty());
        when(limits.containerCpuUnits()).thenReturn(bounded ? Optional.of(256) : Optional.empty());
        when(lifecycle.createAndStartEphemeral(any())).thenThrow(new IllegalStateException("stop once the spec is built"));

        assertThrows(IllegalStateException.class, () -> manager.start("cache", "valkey/valkey:8"));

        if (bounded) {
            verify(builder).withMemoryMb(384);
            verify(builder).withCpuUnits(256);
        } else {
            verify(builder, never()).withMemoryMb(anyInt());
            verify(builder, never()).withCpuUnits(anyInt());
        }
    }
    @ParameterizedTest
    @ValueSource(strings = {"", "ops-network"})
    void theBackendJoinsMemoryDbsOwnNetworkAsItsMemberUnlessTheKeyNamesAnother(String configured) {
        Optional<String> key = configured.isEmpty() ? Optional.empty() : Optional.of(configured);
        String expected = configured.isEmpty() ? "floci-aws-backend-memorydb" : configured;
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.MemoryDbServiceConfig memorydb = mock(EmulatorConfig.MemoryDbServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.memorydb()).thenReturn(memorydb);
        when(memorydb.dockerNetwork()).thenReturn(key);
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        BackendNetworks networks = mock(BackendNetworks.class);
        when(networks.network("memorydb", key)).thenReturn(expected);
        MemoryDbContainerManager manager = new MemoryDbContainerManager(containerBuilder, lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"), networks);
        when(lifecycle.createAndStartEphemeral(any())).thenThrow(new IllegalStateException("stop once the spec is built"));

        assertThrows(IllegalStateException.class, () -> manager.start("cache", "valkey/valkey:8"));

        verify(builder).withNetworkMode(expected);
        verify(builder, never()).withDockerNetwork(any());
        verify(builder).withLabels(BackendNetworks.memberLabels("memorydb"));
        // The network is made, or its mode changed, only once the stale container under the name is gone.
        InOrder order = inOrder(lifecycle, networks);
        order.verify(lifecycle).removeIfFlociCreatedExistsStrict(anyString(), Mockito.eq(true), any());
        order.verify(networks).network("memorydb", key);
    }

    @Test
    void aBackendNetworkThatCannotBeUsedFailsTheStartBeforeAContainerIsCreated() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.MemoryDbServiceConfig memorydb = mock(EmulatorConfig.MemoryDbServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.memorydb()).thenReturn(memorydb);
        when(memorydb.dockerNetwork()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        BackendNetworks networks = mock(BackendNetworks.class);
        when(networks.network("memorydb", Optional.empty()))
                .thenThrow(new IllegalStateException("Docker network floci-aws-backend-memorydb exists"));
        MemoryDbContainerManager manager = new MemoryDbContainerManager(mock(ContainerBuilder.class), lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"), networks);

        assertThrows(IllegalStateException.class, () -> manager.start("cache", "valkey/valkey:8"));

        verify(lifecycle, never()).createAndStartEphemeral(any());
    }

    /** Only Floci's own proxy dials the MemoryDB backend, so its port never leaves the host's loopback address. */
    @Test
    void theBackendPortIsPublishedOnLoopbackOnly() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.MemoryDbServiceConfig limits = mock(EmulatorConfig.MemoryDbServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.memorydb()).thenReturn(limits);
        when(limits.dockerNetwork()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        MemoryDbContainerManager manager = new MemoryDbContainerManager(containerBuilder, lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"), mock(BackendNetworks.class));
        when(lifecycle.createAndStartEphemeral(any())).thenThrow(new IllegalStateException("stop once the spec is built"));

        assertThrows(IllegalStateException.class, () -> manager.start("cache", "valkey/valkey:8"));

        verify(builder).withLoopbackPortBinding(6379, 0);
        verify(builder, never()).withDynamicPort(anyInt());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void aNonPositiveLimitFailsBeforeAnythingIsRemovedOrCreated(int limit) {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.MemoryDbServiceConfig limits = mock(EmulatorConfig.MemoryDbServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.memorydb()).thenReturn(limits);
        when(limits.dockerNetwork()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        MemoryDbContainerManager manager = new MemoryDbContainerManager(containerBuilder, lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"), mock(BackendNetworks.class));
        when(limits.containerMemoryMb()).thenReturn(Optional.of(limit));
        when(limits.containerCpuUnits()).thenReturn(Optional.empty());

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> manager.start("cache", "valkey/valkey:8"));

        assertTrue(failure.getMessage().contains("container-memory-mb"), failure.getMessage());
        verify(lifecycle, never()).removeIfFlociCreatedExistsStrict(anyString(), Mockito.anyBoolean(), any());
        verify(lifecycle, never()).createAndStartEphemeral(any());
    }
}
