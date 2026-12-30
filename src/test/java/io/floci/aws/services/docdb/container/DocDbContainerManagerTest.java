package io.floci.aws.services.docdb.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.docdb.model.DocDbCluster;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.SideBySideStops;
import io.floci.aws.testutil.LogCapture;
import io.floci.aws.testutil.SharedDaemon;
import io.floci.core.docker.ContainerDetector;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class DocDbContainerManagerTest {

    private static final Logger LOG = Logger.getLogger(DocDbContainerManagerTest.class);

    @Test
    void tryStartReportsUnavailableInsteadOfThrowingWhenNoDockerDaemonIsReachable() {
        // Floci running inside Docker without a mounted daemon socket: the DocumentDB control
        // plane must keep working, so the failure is reported rather than propagated.
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStartEphemeral(any()))
                .thenThrow(new RuntimeException("java.net.SocketException: No such file or directory"));
        when(lifecycleManager.isDockerReachable()).thenReturn(false);

        DocDbContainerManager manager = newManager(lifecycleManager);

        for (int attempt = 0; attempt < 3; attempt++) {
            assertNull(manager.tryStart("cluster1", "mongo:7.0", "admin", "secret", "us-east-1", null),
                    "attempt " + attempt + " should report unavailable");
        }
        assertFalse(manager.isDockerReachable());
    }

    @Test
    void aRenamedClustersContainerIsNamedAsAStartWouldNameIt() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);

        newManager(lifecycle).renameCluster("orders-container", "us-east-1", "billing");

        verify(lifecycle).rename("orders-container", "floci-aws-docdb-000000000000-us-east-1-billing");
    }

    @Test
    void tryStartPropagatesFailuresRaisedWhileTheDaemonIsReachable() {
        // A reachable daemon that cannot start the container is a genuine failure, not a
        // degraded mode: CreateDBCluster must still surface it.
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStartEphemeral(any()))
                .thenThrow(new RuntimeException("no such image: mongo:7.0"));
        when(lifecycleManager.isDockerReachable()).thenReturn(true);

        DocDbContainerManager manager = newManager(lifecycleManager);

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> manager.tryStart("cluster1", "mongo:7.0", "admin", "secret", "us-east-1", null));
        assertEquals("no such image: mongo:7.0", failure.getMessage());
    }

    @Test
    void tryStartReturnsTheHandleOnceADaemonIsReachable() throws IOException, InterruptedException {
        // Real loopback socket standing in for the Mongo backend's port: the manager's
        // readiness probe only needs a successful TCP connect.
        try (ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread acceptor = new Thread(() -> {
                try (Socket socket = serverSocket.accept()) {
                    socket.getInputStream().read(new byte[1]);
                } catch (IOException e) {
                    // Test teardown races the socket close; nothing left to assert on.
                    LOG.debugv(e, "Acceptor socket closed during test teardown");
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();

            ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
            when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo(
                    "container-id", Map.of(27017, new ContainerLifecycleManager.EndpointInfo(
                            "127.0.0.1", serverSocket.getLocalPort()))));

            DocDbContainerManager manager = newManager(lifecycleManager);

            DocDbContainerHandle handle = manager.tryStart("cluster1", "mongo:7.0", "admin", "secret", "us-east-1", null);

            assertEquals("container-id", handle.getContainerId());
            assertEquals(serverSocket.getLocalPort(), handle.getPort());
            acceptor.join(5000);
        }
    }

    @Test
    void startLabelsContainerWithResourceIdentity() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread acceptor = new Thread(() -> {
                try (Socket socket = serverSocket.accept()) {
                    socket.getInputStream().read(new byte[1]);
                } catch (IOException e) {
                    LOG.debugv(e, "Acceptor socket closed during test teardown");
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();

            ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
            when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo(
                    "container-id", Map.of(27017,
                            new ContainerLifecycleManager.EndpointInfo(
                                    "127.0.0.1", serverSocket.getLocalPort()))));

            ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
            ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            when(containerBuilder.newContainer(anyString())).thenReturn(builder);
            when(builder.build()).thenReturn(new ContainerSpec("test-image"));

            ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
            lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");

            EmulatorConfig config = mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
            EmulatorConfig.DocDbServiceConfig docdb = mock(EmulatorConfig.DocDbServiceConfig.class);
            when(config.services()).thenReturn(services);
            when(services.docdb()).thenReturn(docdb);
            when(docdb.dockerNetwork()).thenReturn(Optional.empty());

            DocDbContainerManager manager = new DocDbContainerManager(containerBuilder, lifecycleManager,
                    logStreamer, mock(ContainerDetector.class), config,
                    new RegionResolver("us-east-1", "000000000000"));

            manager.start("cluster1", "mongo:7.0", "admin", "secret", "eu-west-1", null);

            verify(builder).withLabels(Map.of(
                    "io.floci", "aws",
                    "io.floci.service", "docdb",
                    "io.floci.resource-id", "cluster1",
                    "io.floci.account", "000000000000",
                    "io.floci.region", "eu-west-1",
                    "io.floci.owner", ContainerStorageHelper.ownerIdentity(config)));
            verify(lifecycleManager).removeIfFlociCreatedExistsStrict(
                    eq("floci-aws-docdb-000000000000-eu-west-1-cluster1"), eq(true), any());
            verify(lifecycleManager, never()).removeIfExists(anyString());
            verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
            verify(lifecycleManager, never()).removeIfExistsStrict(anyString(), anyBoolean());
        }
    }

    @Test
    void startRefusesANameHeldByAContainerFlociDidNotCreate() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        doThrow(new IllegalStateException("name held by a container Floci did not create")).when(lifecycle)
                .removeIfFlociCreatedExistsStrict(anyString(), eq(true), any());
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getAccountId()).thenReturn("000000000000");
        DocDbContainerManager manager = newManager(lifecycle, resolver);

        assertThrows(IllegalStateException.class,
                () -> manager.start("cluster1", "mongo:7.0", "admin", "secret", "us-east-1", null));

        verify(lifecycle, never()).removeIfExists(anyString());
        verify(lifecycle, never()).removeIfExistsStrict(anyString());
        verify(lifecycle, never()).removeIfExistsStrict(anyString(), anyBoolean());
        verify(lifecycle, never()).createAndStartEphemeral(any());
    }

    @Test
    void sameNamedClustersHaveIndependentContainersAcrossAccountsAndRegions() throws IOException {
        try (ServerSocket backend = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
            List<String> names = new ArrayList<>();
            doAnswer(call -> {
                names.add(call.getArgument(0));
                return null;
            }).when(lifecycle).removeIfFlociCreatedExistsStrict(anyString(), eq(true), any());
            when(lifecycle.createAndStartEphemeral(any())).thenAnswer(call ->
                    new ContainerLifecycleManager.ContainerInfo("container-" + names.size(), Map.of(27017,
                            new ContainerLifecycleManager.EndpointInfo("127.0.0.1", backend.getLocalPort()))));
            RegionResolver resolver = mock(RegionResolver.class);
            DocDbContainerManager manager = newManager(lifecycle, resolver);
            List<DocDbContainerHandle> handles = new ArrayList<>();
            for (String account : List.of("111111111111", "222222222222")) {
                when(resolver.getAccountId()).thenReturn(account);
                for (String region : List.of("us-east-1", "eu-west-1")) {
                    handles.add(manager.start("shared", "mongo:7.0", "admin", "secret", region, null));
                }
            }
            assertEquals(4, names.stream().distinct().count());
            assertEquals("floci-aws-docdb-111111111111-us-east-1-shared", names.getFirst());
            // Delete reconstructs the handle from persisted metadata, outside its original scope.
            DocDbContainerHandle first = handles.getFirst();
            manager.stop(new DocDbContainerHandle(first.getContainerId(), "shared", first.getHost(), first.getPort()));
            verify(lifecycle, never()).stopAndConfirmRemoved(eq(handles.get(1).getContainerId()), any(), anyInt(), anyBoolean());
            SideBySideStops stops = new SideBySideStops(3);
            when(lifecycle.stopAndConfirmRemoved(any(), any(), anyInt(), anyBoolean())).thenAnswer(stops);
            manager.stopAll();
            stops.assertBegunTogether();
            for (DocDbContainerHandle handle : handles) {
                verify(lifecycle, times(1)).stopAndConfirmRemoved(handle.getContainerId(), handle.getLogStream(), 5, true);
            }
        }
    }

    @Test
    void aClusterWithAVolumeKeepsItsDataInANamedVolumeOfItsOwn() throws IOException {
        try (ServerSocket backend = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            ContainerLifecycleManager lifecycle = backedBy(backend);
            ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            DocDbContainerManager manager = newManager(lifecycle, builder, storage("persistent", null, false));

            manager.start("cluster1", "mongo:7.0", "admin", "secret", "us-east-1", "vol-1");

            verify(lifecycle).ensureOwnedVolume(eq("floci-aws-docdb-vol-1"), any());
            verify(lifecycle, never()).ensureVolume(anyString());
            verify(builder).withNamedVolume("floci-aws-docdb-vol-1", "/data/db");
            verify(builder, never()).withBind(anyString(), anyString());
        }
    }

    @Test
    void aClusterWithAVolumeKeepsItsDataUnderTheHostPersistentPath(@TempDir Path hostPath) throws IOException {
        try (ServerSocket backend = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            ContainerLifecycleManager lifecycle = backedBy(backend);
            ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            DocDbContainerManager manager = newManager(lifecycle, builder,
                    storage("persistent", hostPath.toString(), false));

            manager.start("cluster1", "mongo:7.0", "admin", "secret", "us-east-1", "vol-1");

            Path dataDir = hostPath.resolve("docdb").resolve("vol-1");
            verify(builder).withBind(dataDir.toString(), "/data/db");
            assertTrue(Files.isDirectory(dataDir));
            verify(builder, never()).withNamedVolume(anyString(), anyString());
            verify(lifecycle, never()).ensureVolume(anyString());
            verify(lifecycle, never()).ensureOwnedVolume(anyString(), any());
        }
    }

    @Test
    void aClusterWithoutAVolumeMountsNothing() throws IOException {
        try (ServerSocket backend = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            ContainerLifecycleManager lifecycle = backedBy(backend);
            ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            DocDbContainerManager manager = newManager(lifecycle, builder, storage("memory", null, false));

            manager.start("cluster1", "mongo:7.0", "admin", "secret", "us-east-1", null);

            verify(builder, never()).withNamedVolume(anyString(), anyString());
            verify(builder, never()).withBind(anyString(), anyString());
            verify(lifecycle, never()).ensureVolume(anyString());
            verify(lifecycle, never()).ensureOwnedVolume(anyString(), any());
        }
    }

    @Test
    void aStartThatCannotFinishRemovesTheContainerItStarted() throws IOException {
        try (ServerSocket backend = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            ContainerLifecycleManager lifecycle = backedBy(backend);
            ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
            ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            when(containerBuilder.newContainer(anyString())).thenReturn(builder);
            when(builder.build()).thenReturn(new ContainerSpec("test-image"));
            ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
            when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
            when(logStreamer.attachPolled(anyString(), anyString(), anyString(), anyString(), anyString()))
                    .thenThrow(new IllegalStateException("log stream refused"));
            EmulatorConfig config = mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
            EmulatorConfig.DocDbServiceConfig docdb = mock(EmulatorConfig.DocDbServiceConfig.class);
            when(config.services()).thenReturn(services);
            when(services.docdb()).thenReturn(docdb);
            when(docdb.dockerNetwork()).thenReturn(Optional.empty());
            EmulatorConfig.StorageConfig storage = storage("persistent", null, false);
            when(config.storage()).thenReturn(storage);
            DocDbContainerManager manager = new DocDbContainerManager(containerBuilder, lifecycle, logStreamer,
                    mock(ContainerDetector.class), config, new RegionResolver("us-east-1", "000000000000"));

            assertThrows(IllegalStateException.class,
                    () -> manager.start("cluster1", "mongo:7.0", "admin", "secret", "us-east-1", "vol-1"));

            verify(lifecycle).stopAndConfirmRemoved("container-id", null, 5, true);
            manager.stopAll();
            verify(lifecycle, times(1)).stopAndConfirmRemoved(anyString(), any(), anyInt(), anyBoolean());
            verify(lifecycle, never()).removeOwnedVolume(anyString());
        }
    }

    @Test
    void noContainerStartsOnceShutdownHasBegun() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        DocDbContainerManager manager = newManager(lifecycle);

        manager.stopAll();

        assertTrue(manager.isShuttingDown());
        assertThrows(IllegalStateException.class,
                () -> manager.start("cluster1", "mongo:7.0", "admin", "secret", "us-east-1", null));
        verify(lifecycle, never()).createAndStartEphemeral(any());
    }

    @Test
    void aStartThatShutdownOvertakesRemovesItsContainer() throws IOException {
        try (ServerSocket backend = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
            AtomicReference<DocDbContainerManager> shutDownBy = new AtomicReference<>();
            when(lifecycle.createAndStartEphemeral(any())).thenAnswer(call -> {
                shutDownBy.get().stopAll();
                return new ContainerLifecycleManager.ContainerInfo("container-id", Map.of(27017,
                        new ContainerLifecycleManager.EndpointInfo("127.0.0.1", backend.getLocalPort())));
            });
            DocDbContainerManager manager = newManager(lifecycle);
            shutDownBy.set(manager);

            assertThrows(IllegalStateException.class,
                    () -> manager.start("cluster1", "mongo:7.0", "admin", "secret", "us-east-1", null));

            verify(lifecycle).stopAndConfirmRemoved(eq("container-id"), any(), eq(5), eq(true));
            manager.stopAll();
            verify(lifecycle, times(1)).stopAndConfirmRemoved(anyString(), any(), anyInt(), anyBoolean());
        }
    }

    @Test
    void aSurvivingContainersPasswordIsReadFromItsEnvironment() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        DockerClient docker = mock(DockerClient.class);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        InspectContainerCmd left = mock(InspectContainerCmd.class);
        InspectContainerResponse response = mock(InspectContainerResponse.class);
        ContainerConfig containerConfig = mock(ContainerConfig.class);
        when(docker.inspectContainerCmd("left")).thenReturn(left);
        when(left.exec()).thenReturn(response);
        when(response.getConfig()).thenReturn(containerConfig);
        when(containerConfig.getEnv()).thenReturn(new String[] {
                "MONGO_INITDB_ROOT_USERNAME=admin", "MONGO_INITDB_ROOT_PASSWORD=kept"});
        InspectContainerCmd gone = mock(InspectContainerCmd.class);
        when(docker.inspectContainerCmd("gone")).thenReturn(gone);
        when(gone.exec()).thenThrow(new NotFoundException("No such container: gone"));
        DocDbContainerManager manager = newManager(lifecycle);

        assertEquals("kept", manager.survivingMasterPassword("left"));
        assertNull(manager.survivingMasterPassword("gone"));
        assertNull(manager.survivingMasterPassword(null));
    }

    @Test
    void removingStorageDropsTheVolumeWhenVolumesArePrunedOnDelete() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        DocDbContainerManager manager = newManager(lifecycle, mock(ContainerBuilder.Builder.class),
                storage("persistent", null, true));

        manager.removeStorage("vol-1");

        verify(lifecycle).removeOwnedVolume("floci-aws-docdb-vol-1");
    }

    @Test
    void removingStorageKeepsTheVolumeWhenAPersistentModeRetainsVolumes() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        DocDbContainerManager manager = newManager(lifecycle, mock(ContainerBuilder.Builder.class),
                storage("persistent", null, false));

        manager.removeStorage("vol-1");

        verify(lifecycle, never()).removeOwnedVolume(anyString());
    }

    @Test
    void removingStorageLeavesAHostDirectoryAndAClusterWithoutAVolumeAlone(@TempDir Path hostPath) {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        newManager(lifecycle, mock(ContainerBuilder.Builder.class), storage("persistent", hostPath.toString(), true))
                .removeStorage("vol-1");
        newManager(lifecycle, mock(ContainerBuilder.Builder.class), storage("persistent", null, true))
                .removeStorage(null);

        verify(lifecycle, never()).removeOwnedVolume(anyString());
    }

    @Test
    void discardingStorageDropsTheVolumeEvenWhenThePolicyRetainsVolumes(@TempDir Path hostPath) {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        DocDbContainerManager manager = newManager(lifecycle, mock(ContainerBuilder.Builder.class),
                storage("persistent", null, false));

        manager.discardStorage("vol-1");
        manager.discardStorage(null);
        newManager(lifecycle, mock(ContainerBuilder.Builder.class), storage("persistent", hostPath.toString(), false))
                .discardStorage("vol-2");

        verify(lifecycle).removeOwnedVolume("floci-aws-docdb-vol-1");
        verify(lifecycle, times(1)).removeOwnedVolume(anyString());
    }

    // Catches: a cluster taken for removed while its container or its volume is still there.
    @Test
    void removingAClusterThrowsWhileItsContainerOrVolumeStays() throws IOException {
        try (ServerSocket backend = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            ContainerLifecycleManager lifecycle = backedBy(backend);
            DocDbContainerManager manager = newManager(lifecycle,
                    mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF), storage("persistent", null, true));
            manager.start("cluster1", "mongo:7.0", "admin", "secret", "us-east-1", "vol-1");
            Mockito.clearInvocations(lifecycle);
            doThrow(new IllegalStateException("daemon busy")).doNothing()
                    .when(lifecycle).stopAndRemoveStrict(eq("container-id"), any(), eq(5), eq(true));
            doThrow(new IllegalStateException("volume in use")).doNothing()
                    .when(lifecycle).removeOwnedVolumeStrict("floci-aws-docdb-vol-1");
            // One an earlier run left under the cluster's name goes too, by its ID.
            when(lifecycle.ownContainerId(eq("floci-aws-docdb-000000000000-us-east-1-cluster1"), any()))
                    .thenReturn(Optional.of("left-id"));
            DocDbCluster cluster = cluster("container-id", "vol-1");

            assertThrows(IllegalStateException.class,
                    () -> manager.removeCluster("000000000000", "us-east-1", cluster));
            verify(lifecycle, never()).removeOwnedVolumeStrict(anyString());
            assertThrows(IllegalStateException.class,
                    () -> manager.removeCluster("000000000000", "us-east-1", cluster));
            manager.removeCluster("000000000000", "us-east-1", cluster);

            verify(lifecycle, times(2)).removeOwnedVolumeStrict("floci-aws-docdb-vol-1");
            verify(lifecycle, times(2)).removeIfExistsStrict("left-id", true);
        }
    }

    // Catches: a delete or a reset that another Floci's container under the cluster's name fails for good, or that
    // removes that container.
    @Test
    void anotherFlocisContainerUnderTheClustersNameStaysAndHoldsNothingUp() {
        String name = "floci-aws-docdb-000000000000-us-east-1-cluster1";
        DockerClient docker = SharedDaemon.holdingAnotherFlocis(name, "docdb");
        DocDbContainerManager manager = newManager(SharedDaemon.lifecycleOn(docker),
                mock(ContainerBuilder.Builder.class), storage("memory", null, true));
        DocDbCluster cluster = cluster(null, "vol-1");

        SharedDaemon.assertLeavesAlone(docker, name,
                () -> manager.removeCluster("000000000000", "us-east-1", cluster));
        SharedDaemon.assertLeavesAlone(docker, name,
                () -> manager.removeClusterForReset("000000000000", "us-east-1", cluster));

        // Each went on to the cluster's volume, asking once whether it stays and once at its removal.
        verify(docker, times(4)).inspectVolumeCmd("floci-aws-docdb-vol-1");
    }

    // Catches: a container of this process given up for want of Docker, or a reset that fails for one that is not.
    @Test
    void aResetGivesUpOnlyWhatThisProcessDoesNotRun() throws IOException {
        try (ServerSocket backend = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            ContainerLifecycleManager lifecycle = backedBy(backend);
            DocDbContainerManager manager = newManager(lifecycle,
                    mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF), storage("persistent", null, true));
            manager.start("cluster1", "mongo:7.0", "admin", "secret", "us-east-1", null);
            when(lifecycle.givesUpForReset(anyString(), eq(false))).thenReturn(true);

            manager.removeClusterForReset("000000000000", "us-east-1", cluster("of-an-earlier-run", "vol-1"));
            verify(lifecycle, never()).stopAndRemoveStrict(anyString(), any(), anyInt(), anyBoolean());
            verify(lifecycle, never()).removeOwnedVolumeStrict(anyString());

            manager.removeClusterForReset("000000000000", "us-east-1", cluster("container-id", "vol-1"));
            verify(lifecycle).stopAndRemoveStrict(eq("container-id"), any(), eq(5), eq(true));
        }
    }

    @Test
    void aResetRemovesTheContainersNoClusterIsStoredFor() throws IOException {
        try (ServerSocket backend = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            ContainerLifecycleManager lifecycle = backedBy(backend);
            DocDbContainerManager manager = newManager(lifecycle,
                    mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF), storage("memory", null, false));
            manager.start("cluster1", "mongo:7.0", "admin", "secret", "us-east-1", null);
            doThrow(new IllegalStateException("daemon busy")).doNothing()
                    .when(lifecycle).stopAndRemoveStrict(eq("container-id"), any(), eq(5), eq(true));

            assertThrows(IllegalStateException.class, manager::removeContainersForReset);
            manager.removeContainersForReset();
            manager.removeContainersForReset();

            verify(lifecycle, times(2)).stopAndRemoveStrict(eq("container-id"), any(), eq(5), eq(true));
        }
    }

    /**
     * A container that exited before its port binding was read is handed another server's address, and that
     * server accepts the readiness probe's connection. Its accept must not make the start a success.
     */
    @Test
    void aStartIsNotReadyOnTheAcceptOfAnotherServerWhenItsContainerHasExited() throws IOException {
        try (ServerSocket other = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            ContainerLifecycleManager lifecycle = backedBy(other);
            when(lifecycle.probeContainer("container-id")).thenReturn(ContainerLiveness.NOT_RUNNING);
            DocDbContainerManager manager = newManager(lifecycle);

            RuntimeException failure = assertThrows(RuntimeException.class,
                    () -> manager.start("cluster1", "mongo:7.0", "admin", "secret", "us-east-1", null));

            assertTrue(failure.getMessage().contains("exited before it was ready"), failure.getMessage());
        }
    }

    @Test
    void aStartOnARunningContainerThatAcceptsIsReady() throws IOException {
        try (ServerSocket backend = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            ContainerLifecycleManager lifecycle = backedBy(backend);
            when(lifecycle.probeContainer("container-id")).thenReturn(ContainerLiveness.RUNNING);
            DocDbContainerManager manager = newManager(lifecycle);

            DocDbContainerHandle handle = manager.start("cluster1", "mongo:7.0", "admin", "secret", "us-east-1",
                    null);

            assertEquals(backend.getLocalPort(), handle.getPort());
            verify(lifecycle, Mockito.atLeastOnce()).probeContainer("container-id");
        }
    }

    // Catches: a purge that never finishes for a cluster made without a container where there is no Docker.
    @Test
    void aClusterMadeWithoutDockerGoesWithAWarningNamingItsVolume() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        DocDbContainerManager manager = newManager(lifecycle, mock(ContainerBuilder.Builder.class),
                storage("persistent", null, true));

        assertEquals(List.of("No Docker daemon answers, so the volume floci-aws-docdb-vol-1 was not looked for."
                        + " If it exists, remove it yourself: docker volume rm floci-aws-docdb-vol-1"),
                LogCapture.formattedFromThisThread(ContainerStorageHelper.class,
                        () -> manager.removeCluster("000000000000", "us-east-1", cluster(null, "vol-1"))));
        verify(lifecycle, never()).removeOwnedVolumeStrict(anyString());

        when(lifecycle.isDockerReachable()).thenReturn(true);
        manager.removeCluster("000000000000", "us-east-1", cluster(null, "vol-1"));
        verify(lifecycle).removeOwnedVolumeStrict("floci-aws-docdb-vol-1");
    }

    private static DocDbCluster cluster(String containerId, String volumeId) {
        DocDbCluster cluster = new DocDbCluster();
        cluster.setDbClusterIdentifier("cluster1");
        cluster.setContainerId(containerId);
        cluster.setVolumeId(volumeId);
        return cluster;
    }

    private static ContainerLifecycleManager backedBy(ServerSocket backend) {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.createAndStartEphemeral(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(27017, new ContainerLifecycleManager.EndpointInfo(
                        "127.0.0.1", backend.getLocalPort()))));
        return lifecycle;
    }

    private static EmulatorConfig.StorageConfig storage(String mode, String hostPersistentPath, boolean prune) {
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);
        when(storage.mode()).thenReturn(mode);
        when(storage.hostPersistentPath()).thenReturn(hostPersistentPath);
        when(storage.pruneVolumesOnDelete()).thenReturn(prune);
        return storage;
    }

    private DocDbContainerManager newManager(ContainerLifecycleManager lifecycleManager) {
        return newManager(lifecycleManager, new RegionResolver("us-east-1", "000000000000"));
    }

    private DocDbContainerManager newManager(ContainerLifecycleManager lifecycleManager, RegionResolver resolver) {
        return newManager(lifecycleManager, resolver, mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF), null);
    }

    private DocDbContainerManager newManager(ContainerLifecycleManager lifecycleManager,
                                             ContainerBuilder.Builder builder,
                                             EmulatorConfig.StorageConfig storage) {
        return newManager(lifecycleManager, new RegionResolver("us-east-1", "000000000000"), builder, storage);
    }

    private DocDbContainerManager newManager(ContainerLifecycleManager lifecycleManager, RegionResolver resolver,
                                             ContainerBuilder.Builder builder,
                                             EmulatorConfig.StorageConfig storage) {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));

        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        lenient().when(logStreamer.attachPolled(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(call -> mock(Closeable.class));

        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.DocDbServiceConfig docdb = mock(EmulatorConfig.DocDbServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.docdb()).thenReturn(docdb);
        when(docdb.dockerNetwork()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(storage);

        return new DocDbContainerManager(containerBuilder, lifecycleManager, logStreamer,
                mock(ContainerDetector.class), config, resolver);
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
        EmulatorConfig.DocDbServiceConfig limits = mock(EmulatorConfig.DocDbServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.docdb()).thenReturn(limits);
        when(limits.dockerNetwork()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        DocDbContainerManager manager = new DocDbContainerManager(containerBuilder, lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"));
        when(limits.containerMemoryMb()).thenReturn(bounded ? Optional.of(384) : Optional.empty());
        when(limits.containerCpuUnits()).thenReturn(bounded ? Optional.of(256) : Optional.empty());
        when(lifecycle.createAndStartEphemeral(any())).thenThrow(new IllegalStateException("stop once the spec is built"));

        assertThrows(IllegalStateException.class, () -> manager.start("cluster1", "mongo:7.0", "admin", "secret", "us-east-1", null));

        if (bounded) {
            verify(builder).withMemoryMb(384);
            verify(builder).withCpuUnits(256);
        } else {
            verify(builder, never()).withMemoryMb(anyInt());
            verify(builder, never()).withCpuUnits(anyInt());
        }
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
        EmulatorConfig.DocDbServiceConfig limits = mock(EmulatorConfig.DocDbServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.docdb()).thenReturn(limits);
        when(limits.dockerNetwork()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        DocDbContainerManager manager = new DocDbContainerManager(containerBuilder, lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"));
        when(limits.containerMemoryMb()).thenReturn(Optional.of(limit));
        when(limits.containerCpuUnits()).thenReturn(Optional.empty());

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> manager.start("cluster1", "mongo:7.0", "admin", "secret", "us-east-1", null));

        assertTrue(failure.getMessage().contains("container-memory-mb"), failure.getMessage());
        verify(lifecycle, never()).removeIfFlociCreatedExistsStrict(anyString(), Mockito.anyBoolean(), any());
        verify(lifecycle, never()).createAndStartEphemeral(any());
    }
}
