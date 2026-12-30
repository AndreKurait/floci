package io.floci.aws.services.neptune.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveFromContainerCmd;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.neptune.model.NeptuneCluster;
import io.floci.aws.services.neptune.model.NeptuneDbType;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.SideBySideStops;
import io.floci.aws.testutil.LogCapture;
import io.floci.aws.testutil.SharedDaemon;
import io.floci.core.docker.ContainerDetector;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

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
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class NeptuneContainerManagerTest {

    private static final Logger LOG = Logger.getLogger(NeptuneContainerManagerTest.class);

    @Test
    void stopByClusterIdRemovesByDeterministicNameWhenNothingRegistered() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        NeptuneContainerManager manager = new NeptuneContainerManager(
                mock(ContainerBuilder.class), lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), mock(EmulatorConfig.class), mock(RegionResolver.class),
                mock(BackendNetworks.class));

        // No container was ever registered for this id (e.g. it failed before registration).
        // Rollback still looks under the deterministic name, but removes only a container whose
        // labels show this Floci created it, by its inspected ID.
        manager.stopByClusterId("my-cluster");

        // With the image's anonymous volumes, as stop removes a registered container.
        verify(lifecycleManager).removeIfFlociCreatedExistsStrict(eq("floci-aws-neptune-my-cluster"), eq(true), any());
        verify(lifecycleManager, never()).removeIfExists(anyString());
    }

    @Test
    void aRollbackByIdentityLooksUnderTheNameTheStartUsed() {
        // NeptuneService rolls back by the identity it started with (account, Region and cluster id), so a create that
        // failed before its container was registered is looked for under the very name the start gave it.
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(startWithSetup(lifecycle)).thenThrow(new IllegalStateException("create failed"));
        NeptuneContainerManager manager = newManager(lifecycle);

        assertThrows(IllegalStateException.class, () -> manager.start("cluster1", "tinkerpop/gremlin-server:3.7.3",
                NeptuneDbType.GREMLIN, "000000000000", "us-east-1", null));
        manager.stopByClusterId("000000000000-us-east-1-cluster1");

        ArgumentCaptor<String> startName = ArgumentCaptor.forClass(String.class);
        verify(lifecycle).stopAndRemoveIfFlociCreatedExistsStrict(startName.capture(), anyInt(), eq(true), any());
        assertEquals("floci-aws-neptune-000000000000-us-east-1-cluster1", startName.getValue());
        verify(lifecycle).removeIfFlociCreatedExistsStrict(eq(startName.getValue()), eq(true), any());
    }

    @Test
    void aRenamedClustersContainerIsStoppedByItsNewIdentityAndNotByItsOldOne() throws IOException {
        try (ServerSocket backend = backend(BOLT_REPLY)) {
            ContainerLifecycleManager lifecycle = startsOn(backend, 7687);
            NeptuneContainerManager manager = newManager(lifecycle);
            String container = manager.start("orders", "neo4j:5-community", NeptuneDbType.NEO4J, "000000000000",
                    "us-east-1", null).getContainerId();

            manager.renameCluster(container, "000000000000-us-east-1-orders", "000000000000-us-east-1-billing");

            verify(lifecycle).rename(container, "floci-aws-neptune-000000000000-us-east-1-billing");
            manager.stopByClusterId("000000000000-us-east-1-orders");
            verify(lifecycle, never()).stopAndConfirmRemoved(any(), any(), anyInt(), anyBoolean());
            manager.stopByClusterId("000000000000-us-east-1-billing");
            verify(lifecycle).stopAndConfirmRemoved(eq(container), any(), anyInt(), eq(true));
        }
    }

    @Test
    void tryStartReportsUnavailableInsteadOfThrowingWhenNoDockerDaemonIsReachable() {
        // Floci running inside Docker without a mounted daemon socket: the Neptune control
        // plane must keep working, so the failure is reported rather than propagated.
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(startWithSetup(lifecycleManager))
                .thenThrow(new RuntimeException("java.net.SocketException: No such file or directory"));
        when(lifecycleManager.isDockerReachable()).thenReturn(false);

        NeptuneContainerManager manager = newManager(lifecycleManager);

        for (int attempt = 0; attempt < 3; attempt++) {
            assertNull(manager.tryStart("cluster1", "tinkerpop/gremlin-server:3.7.3", NeptuneDbType.GREMLIN,
                    "000000000000", "us-east-1", null),
                    "attempt " + attempt + " should report unavailable");
        }
        assertFalse(manager.isDockerReachable());
    }

    @Test
    void tryStartPropagatesFailuresRaisedWhileTheDaemonIsReachable() {
        // A reachable daemon that cannot start the container is a genuine failure, not a
        // degraded mode: CreateDBCluster must still surface it.
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(startWithSetup(lifecycleManager))
                .thenThrow(new RuntimeException("no such image: tinkerpop/gremlin-server:3.7.3"));
        when(lifecycleManager.isDockerReachable()).thenReturn(true);

        NeptuneContainerManager manager = newManager(lifecycleManager);

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> manager.tryStart("cluster1", "tinkerpop/gremlin-server:3.7.3", NeptuneDbType.GREMLIN,
                        "000000000000", "us-east-1", null));
        assertEquals("no such image: tinkerpop/gremlin-server:3.7.3", failure.getMessage());
    }

    @Test
    void tryStartReturnsTheHandleOnceADaemonIsReachable() throws IOException, InterruptedException {
        // Real loopback socket standing in for the Gremlin backend's port: any reply to the
        // manager's readiness probe confirms it is listening.
        try (ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread responder = new Thread(() -> {
                try (Socket socket = serverSocket.accept()) {
                    socket.getInputStream().read(new byte[64]);
                    OutputStream out = socket.getOutputStream();
                    out.write("HTTP/1.1 400 Bad Request\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (IOException e) {
                    // Test teardown races the socket close; nothing left to assert on.
                    LOG.debugv(e, "Acceptor socket closed during test teardown");
                }
            });
            responder.setDaemon(true);
            responder.start();

            ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
            when(startWithSetup(lifecycleManager)).thenReturn(new ContainerLifecycleManager.ContainerInfo(
                    "container-id", Map.of(8182, new ContainerLifecycleManager.EndpointInfo(
                            "127.0.0.1", serverSocket.getLocalPort()))));

            NeptuneContainerManager manager = newManager(lifecycleManager);

            NeptuneContainerHandle handle =
                    manager.tryStart("cluster1", "tinkerpop/gremlin-server:3.7.3", NeptuneDbType.GREMLIN,
                            "000000000000", "us-east-1", null);

            assertEquals("container-id", handle.getContainerId());
            assertEquals(serverSocket.getLocalPort(), handle.getPort());
            responder.join(5000);
        }
    }

    @Test
    void startLabelsContainerWithResourceIdentity() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread responder = new Thread(() -> {
                try (Socket socket = serverSocket.accept()) {
                    socket.getInputStream().read(new byte[64]);
                    OutputStream out = socket.getOutputStream();
                    out.write("HTTP/1.1 400 Bad Request\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (IOException e) {
                    LOG.debugv(e, "Acceptor socket closed during test teardown");
                }
            });
            responder.setDaemon(true);
            responder.start();

            ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
            when(startWithSetup(lifecycleManager)).thenReturn(new ContainerLifecycleManager.ContainerInfo(
                    "container-id", Map.of(8182, new ContainerLifecycleManager.EndpointInfo(
                            "127.0.0.1", serverSocket.getLocalPort()))));

            ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
            ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            when(containerBuilder.newContainer(anyString())).thenReturn(builder);
            when(builder.build()).thenReturn(new ContainerSpec("test-image"));

            EmulatorConfig config = mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
            EmulatorConfig.NeptuneServiceConfig neptune = mock(EmulatorConfig.NeptuneServiceConfig.class);
            when(config.services()).thenReturn(services);
            when(services.neptune()).thenReturn(neptune);
            when(neptune.dockerNetwork()).thenReturn(Optional.empty());

            NeptuneContainerManager manager = new NeptuneContainerManager(containerBuilder, lifecycleManager,
                    mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                    new RegionResolver("us-east-1", "000000000000"), mock(BackendNetworks.class));

            manager.start("cluster1", "tinkerpop/gremlin-server:3.7.3", NeptuneDbType.GREMLIN,
                    "111111111111", "eu-west-1", null);

            verify(builder).withLabels(Map.of(
                    "io.floci", "aws",
                    "io.floci.service", "neptune",
                    "io.floci.resource-id", "cluster1",
                    "io.floci.account", "111111111111",
                    "io.floci.region", "eu-west-1",
                    "io.floci.owner", ContainerStorageHelper.ownerIdentity(config)));
            verify(builder).withName("floci-aws-neptune-111111111111-eu-west-1-cluster1");
        }
    }

    @Test
    void aNeo4jClusterWithAVolumeKeepsItsDataDirectoryThere() throws IOException {
        try (ServerSocket backend = backend(BOLT_REPLY)) {
            ContainerLifecycleManager lifecycle = startsOn(backend, 7687);
            ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            NeptuneContainerManager manager = newManager(lifecycle, builder, storage("persistent", null, false));

            manager.start("cluster1", "neo4j:5-community", NeptuneDbType.NEO4J, "000000000000", "us-east-1",
                    "vol-1");

            verify(lifecycle).ensureOwnedVolume(eq("floci-aws-neptune-vol-1"), any());
            verify(lifecycle, never()).ensureVolume(anyString());
            verify(builder).withNamedVolume("floci-aws-neptune-vol-1", "/data");
            verify(builder, never()).withUser(anyString());
            verify(lifecycle).createAndStartEphemeral(any(ContainerSpec.class));
        }
    }

    @Test
    void aGremlinClusterWithAVolumeSavesItsGraphThere() throws IOException {
        try (ServerSocket backend = backend(GREMLIN_REPLY)) {
            ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
            ArgumentCaptor<Consumer<String>> beforeStart = ArgumentCaptor.captor();
            when(lifecycle.createAndStartEphemeral(any(ContainerSpec.class), any(), beforeStart.capture()))
                    .thenReturn(info(backend, 8182));
            DockerClient docker = mock(DockerClient.class);
            CopyArchiveToContainerCmd copy = mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
            when(lifecycle.getDockerClient()).thenReturn(docker);
            when(docker.copyArchiveToContainerCmd("container-id")).thenReturn(copy);
            ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            NeptuneContainerManager manager = newManager(lifecycle, builder, storage("persistent", null, false));

            manager.start("cluster1", "tinkerpop/gremlin-server:3.7.3", NeptuneDbType.GREMLIN, "000000000000",
                    "us-east-1", "vol-1");
            beforeStart.getValue().accept("container-id");

            verify(builder).withNamedVolume("floci-aws-neptune-vol-1", "/opt/gremlin-server/data");
            verify(builder, never()).withUser(anyString());
            verify(copy).withRemotePath("/opt/gremlin-server/conf");
            ArgumentCaptor<InputStream> tar = ArgumentCaptor.forClass(InputStream.class);
            verify(copy).withTarInputStream(tar.capture());
            String archive = new String(tar.getValue().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(archive.contains("tinkergraph-empty.properties"), archive);
            assertTrue(archive.contains(
                    "gremlin.tinkergraph.graphLocation=/opt/gremlin-server/data/floci-graph.kryo\n"), archive);
            assertTrue(archive.contains("gremlin.tinkergraph.graphFormat=gryo\n"), archive);
            assertTrue(archive.contains("gremlin.tinkergraph.vertexIdManager=LONG\n"), archive);
            verify(copy).exec();
        }
    }

    @Test
    void aGremlinImageLaidOutOtherwiseStillStartsWithItsGraphInMemory() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        ArgumentCaptor<Consumer<String>> beforeStart = ArgumentCaptor.captor();
        DockerClient docker = mock(DockerClient.class);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        when(docker.copyArchiveToContainerCmd("container-id"))
                .thenThrow(new NotFoundException("Could not find the file /opt/gremlin-server/conf in container"));
        when(lifecycle.createAndStartEphemeral(any(ContainerSpec.class), any(), beforeStart.capture()))
                .thenThrow(new IllegalStateException("stop after capturing the setup"));
        NeptuneContainerManager manager = newManager(lifecycle, mock(ContainerBuilder.Builder.class,
                Mockito.RETURNS_SELF), storage("persistent", null, false));
        assertThrows(IllegalStateException.class, () -> manager.start("cluster1", "custom/gremlin:1",
                NeptuneDbType.GREMLIN, "000000000000", "us-east-1", "vol-1"));

        beforeStart.getValue().accept("container-id");

        verify(docker, Mockito.atLeastOnce()).copyArchiveToContainerCmd("container-id");
    }

    @Test
    void aGremlinClusterUnderTheHostPathRunsAsRootToWriteItsGraph(@TempDir Path hostPath) throws IOException {
        try (ServerSocket backend = backend(GREMLIN_REPLY)) {
            ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
            when(startWithSetup(lifecycle))
                    .thenReturn(info(backend, 8182));
            ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            NeptuneContainerManager manager = newManager(lifecycle, builder,
                    storage("persistent", hostPath.toString(), false));

            manager.start("cluster1", "tinkerpop/gremlin-server:3.7.3", NeptuneDbType.GREMLIN, "000000000000",
                    "us-east-1", "vol-1");

            Path dataDir = hostPath.resolve("neptune").resolve("vol-1");
            verify(builder).withBind(dataDir.toString(), "/opt/gremlin-server/data");
            assertTrue(Files.isDirectory(dataDir));
            verify(builder).withUser("0");
            verify(builder, never()).withNamedVolume(anyString(), anyString());
        }
    }

    @Test
    void aNeo4jClusterUnderTheHostPathKeepsTheImagesUser(@TempDir Path hostPath) throws IOException {
        try (ServerSocket backend = backend(BOLT_REPLY)) {
            ContainerLifecycleManager lifecycle = startsOn(backend, 7687);
            ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            NeptuneContainerManager manager = newManager(lifecycle, builder,
                    storage("persistent", hostPath.toString(), false));

            manager.start("cluster1", "neo4j:5-community", NeptuneDbType.NEO4J, "000000000000", "us-east-1",
                    "vol-1");

            verify(builder).withBind(hostPath.resolve("neptune").resolve("vol-1").toString(), "/data");
            verify(builder, never()).withUser(anyString());
        }
    }

    @Test
    void aClusterWithoutAVolumeMountsNothingAndKeepsTheImagesGraph() throws IOException {
        try (ServerSocket backend = backend(GREMLIN_REPLY)) {
            ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
            ArgumentCaptor<Consumer<String>> beforeStart = ArgumentCaptor.captor();
            when(lifecycle.createAndStartEphemeral(any(ContainerSpec.class), any(), beforeStart.capture()))
                    .thenReturn(info(backend, 8182));
            DockerClient docker = serverConfiguration(lifecycle, DEFAULT_GREMLIN_SERVER_YAML);
            CopyArchiveToContainerCmd copy = mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
            when(docker.copyArchiveToContainerCmd("container-id")).thenReturn(copy);
            ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            NeptuneContainerManager manager = newManager(lifecycle, builder, storage("memory", null, false));

            manager.start("cluster1", "tinkerpop/gremlin-server:3.7.3", NeptuneDbType.GREMLIN, "000000000000",
                    "us-east-1", null);
            beforeStart.getValue().accept("container-id");

            verify(builder, never()).withNamedVolume(anyString(), anyString());
            verify(builder, never()).withBind(anyString(), anyString());
            ArgumentCaptor<InputStream> tar = ArgumentCaptor.forClass(InputStream.class);
            verify(copy).withTarInputStream(tar.capture());
            String archive = new String(tar.getValue().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(archive.contains("gremlin-server.yaml"), archive);
            assertFalse(archive.contains("gremlin.tinkergraph.graphLocation"),
                    "the image's graph properties are left as they are");
        }
    }

    @Test
    void aGremlinServerGainsTheGremlinLangEngineInItsOwnConfigurationBeforeItStarts() throws IOException {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        DockerClient docker = serverConfiguration(lifecycle, DEFAULT_GREMLIN_SERVER_YAML);
        CopyArchiveToContainerCmd copy = mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
        when(docker.copyArchiveToContainerCmd("container-id")).thenReturn(copy);
        ArgumentCaptor<Consumer<String>> beforeStart = ArgumentCaptor.captor();
        when(lifecycle.createAndStartEphemeral(any(ContainerSpec.class), any(), beforeStart.capture()))
                .thenThrow(new IllegalStateException("stop after capturing the setup"));
        NeptuneContainerManager manager = newManager(lifecycle);
        assertThrows(IllegalStateException.class, () -> manager.start("cluster1", "tinkerpop/gremlin-server:3.7.3",
                NeptuneDbType.GREMLIN, "000000000000", "us-east-1", null));

        beforeStart.getValue().accept("container-id");

        verify(copy).withRemotePath("/opt/gremlin-server/conf");
        ArgumentCaptor<InputStream> tar = ArgumentCaptor.forClass(InputStream.class);
        verify(copy).withTarInputStream(tar.capture());
        String archive = new String(tar.getValue().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(archive.contains("scriptEngines: {\n  gremlin-lang: {},\n  gremlin-groovy: {"), archive);
        assertTrue(archive.contains("channelizer: org.apache.tinkerpop.gremlin.server.channel.WsAndHttpChannelizer"),
                "Gremlin over HTTP as well as WebSocket: " + archive);
        assertTrue(archive.contains("evaluationTimeout: 30000"), "the rest of the image's configuration is kept");
    }

    @Test
    void onlyTheDefaultWebSocketChannelizerIsSwitchedToServeHttpToo() {
        assertEquals(DEFAULT_GREMLIN_SERVER_YAML.replace("channel.WebSocketChannelizer", "channel.WsAndHttpChannelizer"),
                NeptuneContainerManager.servingHttp(DEFAULT_GREMLIN_SERVER_YAML));
        String custom = "channelizer: org.example.CustomChannelizer\n";
        assertEquals(custom, NeptuneContainerManager.servingHttp(custom));
    }

    @Test
    void theGremlinLangEngineIsAddedOnceAndOnlyToAScriptEnginesMap() {
        String offered = NeptuneContainerManager.withGremlinLang(DEFAULT_GREMLIN_SERVER_YAML).orElseThrow();

        assertTrue(offered.contains("scriptEngines: {\n  gremlin-lang: {},\n  gremlin-groovy: {"), offered);
        assertEquals(offered.replace("\n  gremlin-lang: {},", ""), DEFAULT_GREMLIN_SERVER_YAML);
        assertEquals(Optional.of(offered), NeptuneContainerManager.withGremlinLang(offered), "already listed");
        assertEquals(Optional.empty(), NeptuneContainerManager.withGremlinLang("host: localhost\nport: 8182\n"));
        assertEquals(Optional.empty(), NeptuneContainerManager.withGremlinLang(
                "# gremlin-lang: {}\nscriptEngines:\n  gremlin-groovy:\n    plugins: {}\n"),
                "a block-style map, which Floci does not edit, and a commented-out key");
    }

    @Test
    void noContainerStartsOnceShutdownHasBegun() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        NeptuneContainerManager manager = newManager(lifecycle);

        manager.stopAll();

        assertTrue(manager.isShuttingDown());
        assertThrows(IllegalStateException.class, () -> manager.start("cluster1", "tinkerpop/gremlin-server:3.7.3",
                NeptuneDbType.GREMLIN, "000000000000", "us-east-1", null));
        startWithSetup(verify(lifecycle, never()));
    }

    @Test
    void shutdownStopsTheContainersSideBySide() throws IOException {
        try (ServerSocket first = backend(GREMLIN_REPLY); ServerSocket second = backend(GREMLIN_REPLY)) {
            ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
            when(startWithSetup(lifecycle)).thenReturn(info(first, 8182), info(second, 8182));
            NeptuneContainerManager manager = newManager(lifecycle);
            for (String cluster : List.of("cluster1", "cluster2")) {
                manager.start(cluster, "tinkerpop/gremlin-server:3.7.3", NeptuneDbType.GREMLIN, "000000000000",
                        "us-east-1", null);
            }
            SideBySideStops stops = new SideBySideStops(2);
            when(lifecycle.stopAndConfirmRemoved(any(), any(), anyInt(), anyBoolean())).thenAnswer(stops);

            manager.stopAll();

            stops.assertBegunTogether();
            verify(lifecycle, times(2)).stopAndConfirmRemoved(eq("container-id"), any(), eq(30), eq(true));
        }
    }

    @Test
    void aStartThatShutdownOvertakesFailsWithItsContainerLeftToRemoveByIdentity() throws IOException {
        try (ServerSocket backend = backend(GREMLIN_REPLY)) {
            ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
            AtomicReference<NeptuneContainerManager> shutDownBy = new AtomicReference<>();
            when(startWithSetup(lifecycle)).thenAnswer(call -> {
                shutDownBy.get().stopAll();
                return info(backend, 8182);
            });
            NeptuneContainerManager manager = newManager(lifecycle);
            shutDownBy.set(manager);

            assertThrows(IllegalStateException.class, () -> manager.start("cluster1",
                    "tinkerpop/gremlin-server:3.7.3", NeptuneDbType.GREMLIN, "000000000000", "us-east-1", null));
            manager.stopByClusterId("000000000000-us-east-1-cluster1");

            verify(lifecycle).stopAndConfirmRemoved(eq("container-id"), any(), eq(30), eq(true));
        }
    }

    @Test
    void aContainerLeftUnderTheNameStopsCleanlyBeforeTheNewOneStarts() throws IOException {
        try (ServerSocket backend = backend(GREMLIN_REPLY)) {
            ContainerLifecycleManager lifecycle = startsOn(backend, 8182);
            NeptuneContainerManager manager = newManager(lifecycle, mock(ContainerBuilder.Builder.class,
                    Mockito.RETURNS_SELF), storage("persistent", null, false));

            manager.start("cluster1", "tinkerpop/gremlin-server:3.7.3", NeptuneDbType.GREMLIN, "000000000000",
                    "us-east-1", null);

            InOrder order = Mockito.inOrder(lifecycle);
            // Stopped cleanly first, then removed with the image's anonymous volumes, as stop removes one.
            order.verify(lifecycle).stopAndRemoveIfFlociCreatedExistsStrict(
                    eq("floci-aws-neptune-000000000000-us-east-1-cluster1"), eq(30), eq(true), any());
            startWithSetup(order.verify(lifecycle));
            verify(lifecycle, never()).removeIfExists(anyString());
            verify(lifecycle, never()).stopAndRemove("floci-aws-neptune-000000000000-us-east-1-cluster1", null, 30);
        }
    }

    @Test
    void aStartRefusesANameHeldByAContainerFlociDidNotCreate() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        Mockito.doThrow(new IllegalStateException("name held by a container Floci did not create")).when(lifecycle)
                .stopAndRemoveIfFlociCreatedExistsStrict(anyString(), eq(30), eq(true), any());
        NeptuneContainerManager manager = newManager(lifecycle);

        assertThrows(IllegalStateException.class, () -> manager.start("cluster1", "tinkerpop/gremlin-server:3.7.3",
                NeptuneDbType.GREMLIN, "000000000000", "us-east-1", null));

        startWithSetup(verify(lifecycle, never()));
        verify(lifecycle, never()).stopAndRemove(anyString(), any(), ArgumentMatchers.anyInt());
    }

    @Test
    void aContainerHasTimeToSaveItsGraphWhenItStops() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        NeptuneContainerHandle handle = new NeptuneContainerHandle("container-id", "cluster1", "127.0.0.1", 8182);

        newManager(lifecycle).stop(handle);

        verify(lifecycle).stopAndConfirmRemoved("container-id", null, 30, true);
    }

    @Test
    void removingStorageFollowsThePolicyAndLeavesHostDirectoriesAlone(@TempDir Path hostPath) {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        newManager(lifecycle, mock(ContainerBuilder.Builder.class), storage("persistent", null, false))
                .removeStorage("kept");
        newManager(lifecycle, mock(ContainerBuilder.Builder.class), storage("persistent", hostPath.toString(), true))
                .removeStorage("host");
        NeptuneContainerManager pruning = newManager(lifecycle, mock(ContainerBuilder.Builder.class),
                storage("persistent", null, true));
        pruning.removeStorage(null);
        pruning.removeStorage("pruned");

        verify(lifecycle).removeOwnedVolume("floci-aws-neptune-pruned");
        verify(lifecycle, times(1)).removeOwnedVolume(anyString());
    }

    @Test
    void removingStorageFollowsNeptunesOwnStorageMode() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        newManager(lifecycle, mock(ContainerBuilder.Builder.class), storage("memory", "persistent", null, false))
                .removeStorage("kept-by-neptune");
        newManager(lifecycle, mock(ContainerBuilder.Builder.class), storage("persistent", "memory", null, false))
                .removeStorage("neptune-in-memory");
        newManager(lifecycle, mock(ContainerBuilder.Builder.class), storage("memory", null, null, false))
                .removeStorage("all-in-memory");

        verify(lifecycle, never()).removeOwnedVolume("floci-aws-neptune-kept-by-neptune");
        verify(lifecycle).removeOwnedVolume("floci-aws-neptune-neptune-in-memory");
        verify(lifecycle).removeOwnedVolume("floci-aws-neptune-all-in-memory");
    }

    // Catches: a cluster taken for removed while its container or its volume is still there.
    @Test
    void removingAClusterThrowsWhileItsContainerOrVolumeStays() throws IOException {
        try (ServerSocket backend = backend(GREMLIN_REPLY)) {
            ContainerLifecycleManager lifecycle = startsOn(backend, 8182);
            NeptuneContainerManager manager = startedManager(lifecycle);
            Mockito.clearInvocations(lifecycle);
            doThrow(new IllegalStateException("daemon busy")).doNothing()
                    .when(lifecycle).stopAndRemoveStrict(eq("container-id"), any(), eq(30), eq(true));
            doThrow(new IllegalStateException("volume in use")).doNothing()
                    .when(lifecycle).removeOwnedVolumeStrict("floci-aws-neptune-vol-1");
            // One an earlier run left under the cluster's name goes too, by its ID and as cleanly.
            when(lifecycle.ownContainerId(eq("floci-aws-neptune-" + IDENTITY), any()))
                    .thenReturn(Optional.of("left-id"));
            NeptuneCluster cluster = cluster("container-id");

            assertThrows(IllegalStateException.class, () -> manager.removeCluster(IDENTITY, cluster));
            verify(lifecycle, never()).removeOwnedVolumeStrict(anyString());
            assertThrows(IllegalStateException.class, () -> manager.removeCluster(IDENTITY, cluster));
            manager.removeCluster(IDENTITY, cluster);

            verify(lifecycle, times(2)).removeOwnedVolumeStrict("floci-aws-neptune-vol-1");
            verify(lifecycle, times(2)).stopAndRemoveStrict("left-id", null, 30, true);
        }
    }

    // Catches: a delete or a reset that another Floci's container under the cluster's name fails for good, or that
    // removes that container.
    @Test
    void anotherFlocisContainerUnderTheClustersNameStaysAndHoldsNothingUp() {
        String name = "floci-aws-neptune-" + IDENTITY;
        DockerClient docker = SharedDaemon.holdingAnotherFlocis(name, "neptune");
        NeptuneContainerManager manager = newManager(SharedDaemon.lifecycleOn(docker),
                mock(ContainerBuilder.Builder.class), storage("memory", null, true));

        SharedDaemon.assertLeavesAlone(docker, name, () -> manager.removeCluster(IDENTITY, cluster(null)));
        SharedDaemon.assertLeavesAlone(docker, name, () -> manager.removeClusterForReset(IDENTITY, cluster(null)));

        // Each went on to the cluster's volume, asking once whether it stays and once at its removal.
        verify(docker, times(4)).inspectVolumeCmd("floci-aws-neptune-vol-1");
    }

    // Catches: a container of this process given up for want of Docker, or a reset that fails for one that is not.
    @Test
    void aResetGivesUpOnlyWhatThisProcessDoesNotRun() throws IOException {
        try (ServerSocket backend = backend(GREMLIN_REPLY)) {
            ContainerLifecycleManager lifecycle = startsOn(backend, 8182);
            NeptuneContainerManager manager = startedManager(lifecycle);
            when(lifecycle.givesUpForReset(anyString(), eq(false))).thenReturn(true);

            manager.removeClusterForReset("000000000000-us-east-1-earlier", cluster("of-an-earlier-run"));
            verify(lifecycle, never()).stopAndRemoveStrict(anyString(), any(), anyInt(), anyBoolean());
            verify(lifecycle, never()).removeOwnedVolumeStrict(anyString());

            manager.removeClusterForReset(IDENTITY, cluster("container-id"));
            verify(lifecycle).stopAndRemoveStrict(eq("container-id"), any(), eq(30), eq(true));
        }
    }

    @Test
    void aResetRemovesTheContainersNoClusterIsStoredFor() throws IOException {
        try (ServerSocket backend = backend(GREMLIN_REPLY)) {
            ContainerLifecycleManager lifecycle = startsOn(backend, 8182);
            NeptuneContainerManager manager = startedManager(lifecycle);
            doThrow(new IllegalStateException("daemon busy")).doNothing()
                    .when(lifecycle).stopAndRemoveStrict(eq("container-id"), any(), eq(30), eq(true));

            assertThrows(IllegalStateException.class, manager::removeContainersForReset);
            manager.removeContainersForReset();
            manager.removeContainersForReset();

            verify(lifecycle, times(2)).stopAndRemoveStrict(eq("container-id"), any(), eq(30), eq(true));
        }
    }

    // Catches: a purge that never finishes for a cluster made without a container where there is no Docker.
    @Test
    void aClusterMadeWithoutDockerGoesWithAWarningNamingItsVolume() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        NeptuneContainerManager manager = newManager(lifecycle, mock(ContainerBuilder.Builder.class),
                storage("memory", "persistent", null, true));

        assertEquals(List.of("No Docker daemon answers, so the volume floci-aws-neptune-vol-1 was not looked for."
                        + " If it exists, remove it yourself: docker volume rm floci-aws-neptune-vol-1"),
                LogCapture.formattedFromThisThread(ContainerStorageHelper.class,
                        () -> manager.removeCluster(IDENTITY, cluster(null))));
        verify(lifecycle, never()).removeOwnedVolumeStrict(anyString());

        when(lifecycle.isDockerReachable()).thenReturn(true);
        manager.removeCluster(IDENTITY, cluster(null));
        verify(lifecycle).removeOwnedVolumeStrict("floci-aws-neptune-vol-1");
    }

    @Test
    void removingAClusterKeepsTheVolumeNeptunesOwnStorageModeRetains() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);

        newManager(lifecycle, mock(ContainerBuilder.Builder.class), storage("memory", "persistent", null, false))
                .removeCluster(IDENTITY, cluster("container-id"));

        verify(lifecycle).stopAndRemoveStrict("container-id", null, 30, true);
        verify(lifecycle, never()).removeOwnedVolumeStrict(anyString());
    }

    private static final String IDENTITY = "000000000000-us-east-1-cluster1";

    /** A manager that removes volumes, running the container {@code container-id} of {@code cluster1}. */
    private NeptuneContainerManager startedManager(ContainerLifecycleManager lifecycle) {
        NeptuneContainerManager manager = newManager(lifecycle,
                mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF), storage("persistent", null, true));
        manager.start("cluster1", "tinkerpop/gremlin-server:3.7.3", NeptuneDbType.GREMLIN, "000000000000",
                "us-east-1", null);
        return manager;
    }

    private static NeptuneCluster cluster(String containerId) {
        NeptuneCluster cluster = new NeptuneCluster();
        cluster.setDbClusterIdentifier("cluster1");
        cluster.setContainerId(containerId);
        cluster.setVolumeId("vol-1");
        return cluster;
    }

    @Test
    void discardingStorageDropsTheVolumeEvenWhenThePolicyRetainsVolumes(@TempDir Path hostPath) {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        NeptuneContainerManager manager = newManager(lifecycle, mock(ContainerBuilder.Builder.class),
                storage("persistent", null, false));

        manager.discardStorage("vol-1");
        manager.discardStorage(null);
        newManager(lifecycle, mock(ContainerBuilder.Builder.class), storage("persistent", hostPath.toString(), false))
                .discardStorage("vol-2");

        verify(lifecycle).removeOwnedVolume("floci-aws-neptune-vol-1");
        verify(lifecycle, times(1)).removeOwnedVolume(anyString());
    }

    /**
     * A container that exited before its port binding was read is handed another server's address, and that
     * server answers the readiness probe. Its answer must not make the start a success.
     */
    @ParameterizedTest
    @ValueSource(strings = {"GREMLIN", "NEO4J"})
    void aStartIsNotReadyOnTheAnswerOfAnotherServerWhenItsContainerHasExited(String type) throws IOException {
        NeptuneDbType dbType = NeptuneDbType.valueOf(type);
        try (ServerSocket other = backend(dbType == NeptuneDbType.GREMLIN ? GREMLIN_REPLY : BOLT_REPLY)) {
            ContainerLifecycleManager lifecycle = startsOn(other, dbType == NeptuneDbType.GREMLIN ? 8182 : 7687);
            when(lifecycle.probeContainer("container-id")).thenReturn(ContainerLiveness.NOT_RUNNING);
            NeptuneContainerManager manager = newManager(lifecycle);

            RuntimeException failure = assertThrows(RuntimeException.class, () -> manager.start("cluster1",
                    "image:1", dbType, "000000000000", "us-east-1", null));

            assertTrue(failure.getMessage().contains("exited before it was ready"), failure.getMessage());
        }
    }

    @Test
    void aStartOnARunningContainerThatAnswersIsReady() throws IOException {
        try (ServerSocket backend = backend(BOLT_REPLY)) {
            ContainerLifecycleManager lifecycle = startsOn(backend, 7687);
            when(lifecycle.probeContainer("container-id")).thenReturn(ContainerLiveness.RUNNING);
            NeptuneContainerManager manager = newManager(lifecycle);

            NeptuneContainerHandle handle = manager.start("cluster1", "neo4j:5-community", NeptuneDbType.NEO4J,
                    "000000000000", "us-east-1", null);

            assertEquals(backend.getLocalPort(), handle.getPort());
            verify(lifecycle, Mockito.atLeastOnce()).probeContainer("container-id");
        }
    }

    private static final byte[] GREMLIN_REPLY = "HTTP/1.1 400 Bad Request\r\n\r\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] BOLT_REPLY = {0x00, 0x00, 0x00, 0x05};

    /** A loopback backend that answers one readiness probe with {@code reply}. */
    private static ServerSocket backend(byte[] reply) throws IOException {
        ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread responder = new Thread(() -> {
            try (Socket socket = serverSocket.accept()) {
                socket.getInputStream().read(new byte[64]);
                OutputStream out = socket.getOutputStream();
                out.write(reply);
                out.flush();
            } catch (IOException e) {
                LOG.debugv(e, "Acceptor socket closed during test teardown");
            }
        });
        responder.setDaemon(true);
        responder.start();
        return serverSocket;
    }

    private static ContainerLifecycleManager.ContainerInfo info(ServerSocket backend, int backendPort) {
        return new ContainerLifecycleManager.ContainerInfo("container-id", Map.of(backendPort,
                new ContainerLifecycleManager.EndpointInfo("127.0.0.1", backend.getLocalPort())));
    }

    /** Gremlin Server 3.7.3's own {@code conf/gremlin-server.yaml}, comments aside. */
    private static final String DEFAULT_GREMLIN_SERVER_YAML = String.join("\n",
            "host: localhost",
            "port: 8182",
            "evaluationTimeout: 30000",
            "channelizer: org.apache.tinkerpop.gremlin.server.channel.WebSocketChannelizer",
            "graphs: {",
            "  graph: conf/tinkergraph-empty.properties}",
            "scriptEngines: {",
            "  gremlin-groovy: {",
            "    plugins: { org.apache.tinkerpop.gremlin.server.jsr223.GremlinServerGremlinPlugin: {},",
            "               org.apache.tinkerpop.gremlin.jsr223.ScriptFileGremlinPlugin: {files: "
                    + "[scripts/empty-sample.groovy]}}}}",
            "serializers:",
            "  - { className: org.apache.tinkerpop.gremlin.util.ser.GraphBinaryMessageSerializerV1 }",
            "");

    /** A Docker client, from {@code lifecycle}, whose container holds {@code yaml} as Gremlin Server's configuration. */
    private static DockerClient serverConfiguration(ContainerLifecycleManager lifecycle, String yaml)
            throws IOException {
        DockerClient docker = mock(DockerClient.class);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        CopyArchiveFromContainerCmd read = mock(CopyArchiveFromContainerCmd.class);
        when(docker.copyArchiveFromContainerCmd("container-id", "/opt/gremlin-server/conf/gremlin-server.yaml"))
                .thenReturn(read);
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(archive)) {
            byte[] content = yaml.getBytes(StandardCharsets.UTF_8);
            TarArchiveEntry entry = new TarArchiveEntry("gremlin-server.yaml");
            entry.setSize(content.length);
            tar.putArchiveEntry(entry);
            tar.write(content);
            tar.closeArchiveEntry();
        }
        when(read.exec()).thenReturn(new ByteArrayInputStream(archive.toByteArray()));
        return docker;
    }

    /** The start of a Gremlin Server, which runs a setup on the created container before it starts it. */
    private static ContainerLifecycleManager.ContainerInfo startWithSetup(ContainerLifecycleManager lifecycle) {
        return lifecycle.createAndStartEphemeral(any(ContainerSpec.class), any(),
                ArgumentMatchers.<Consumer<String>>any());
    }

    /** A lifecycle whose start, with a setup to run first, as for Gremlin Server, or without, gives {@code backend}. */
    private static ContainerLifecycleManager startsOn(ServerSocket backend, int backendPort) {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        lenient().when(lifecycle.createAndStartEphemeral(any(ContainerSpec.class)))
                .thenReturn(info(backend, backendPort));
        lenient().when(startWithSetup(lifecycle))
                .thenReturn(info(backend, backendPort));
        return lifecycle;
    }

    private static EmulatorConfig.StorageConfig storage(String mode, String hostPersistentPath, boolean prune) {
        return storage(mode, null, hostPersistentPath, prune);
    }

    /** Storage settings with {@code neptuneMode} as Neptune's own storage mode, none when null. */
    private static EmulatorConfig.StorageConfig storage(String mode, String neptuneMode, String hostPersistentPath,
                                                        boolean prune) {
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);
        EmulatorConfig.ServiceStorageOverrides overrides = mock(EmulatorConfig.ServiceStorageOverrides.class);
        EmulatorConfig.NeptuneStorageConfig neptune = mock(EmulatorConfig.NeptuneStorageConfig.class);
        when(storage.mode()).thenReturn(mode);
        when(storage.hostPersistentPath()).thenReturn(hostPersistentPath);
        when(storage.pruneVolumesOnDelete()).thenReturn(prune);
        lenient().when(storage.services()).thenReturn(overrides);
        lenient().when(overrides.neptune()).thenReturn(neptune);
        lenient().when(neptune.mode()).thenReturn(Optional.ofNullable(neptuneMode));
        return storage;
    }

    private NeptuneContainerManager newManager(ContainerLifecycleManager lifecycleManager,
                                               ContainerBuilder.Builder builder,
                                               EmulatorConfig.StorageConfig storage) {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.NeptuneServiceConfig neptune = mock(EmulatorConfig.NeptuneServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.neptune()).thenReturn(neptune);
        when(neptune.dockerNetwork()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(storage);
        return new NeptuneContainerManager(containerBuilder, lifecycleManager, logStreamer,
                mock(ContainerDetector.class), config, new RegionResolver("us-east-1", "000000000000"),
                mock(BackendNetworks.class));
    }

    private NeptuneContainerManager newManager(ContainerLifecycleManager lifecycleManager) {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));

        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");

        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.NeptuneServiceConfig neptune = mock(EmulatorConfig.NeptuneServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.neptune()).thenReturn(neptune);
        when(neptune.dockerNetwork()).thenReturn(Optional.empty());

        return new NeptuneContainerManager(containerBuilder, lifecycleManager, logStreamer,
                mock(ContainerDetector.class), config, new RegionResolver("us-east-1", "000000000000"),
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
        EmulatorConfig.NeptuneServiceConfig limits = mock(EmulatorConfig.NeptuneServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.neptune()).thenReturn(limits);
        when(limits.dockerNetwork()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        NeptuneContainerManager manager = new NeptuneContainerManager(containerBuilder, lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"), mock(BackendNetworks.class));
        when(limits.containerMemoryMb()).thenReturn(bounded ? Optional.of(384) : Optional.empty());
        when(limits.containerCpuUnits()).thenReturn(bounded ? Optional.of(256) : Optional.empty());
        when(startWithSetup(lifecycle)).thenThrow(new IllegalStateException("stop once the spec is built"));

        assertThrows(IllegalStateException.class, () -> manager.start("cluster1", "tinkerpop/gremlin-server:3.7.3", NeptuneDbType.GREMLIN, "000000000000",
                "us-east-1", null));

        if (bounded) {
            verify(builder).withMemoryMb(384);
            verify(builder).withCpuUnits(256);
        } else {
            verify(builder, never()).withMemoryMb(anyInt());
            verify(builder, never()).withCpuUnits(anyInt());
        }
    }
    /** Only Floci's own proxy dials the Neptune backend, so its port never leaves the host's loopback address. */
    @ParameterizedTest
    @ValueSource(strings = {"", "ops-network"})
    void theBackendJoinsNeptunesOwnNetworkAsItsMemberUnlessTheKeyNamesAnother(String configured) {
        Optional<String> key = configured.isEmpty() ? Optional.empty() : Optional.of(configured);
        String expected = configured.isEmpty() ? "floci-aws-backend-neptune" : configured;
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.NeptuneServiceConfig neptune = mock(EmulatorConfig.NeptuneServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.neptune()).thenReturn(neptune);
        when(neptune.dockerNetwork()).thenReturn(key);
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        BackendNetworks networks = mock(BackendNetworks.class);
        when(networks.network("neptune", key)).thenReturn(expected);
        NeptuneContainerManager manager = new NeptuneContainerManager(containerBuilder, lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"), networks);
        when(startWithSetup(lifecycle))
                .thenThrow(new IllegalStateException("stop once the spec is built"));

        assertThrows(IllegalStateException.class, () -> manager.start("cluster1", "tinkerpop/gremlin-server:3.7.3",
                NeptuneDbType.GREMLIN, "000000000000", "us-east-1", null));

        verify(builder).withNetworkMode(expected);
        verify(builder, never()).withDockerNetwork(any());
        verify(builder).withLabels(BackendNetworks.memberLabels("neptune"));
        // The network is made, or its mode changed, only once a stale container under the name has stopped and gone.
        InOrder order = Mockito.inOrder(lifecycle, networks);
        order.verify(lifecycle).stopAndRemoveIfFlociCreatedExistsStrict(anyString(), anyInt(), eq(true), any());
        order.verify(networks).network("neptune", key);
    }

    @Test
    void aBackendNetworkThatCannotBeUsedFailsTheStartBeforeAContainerIsCreated() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.NeptuneServiceConfig neptune = mock(EmulatorConfig.NeptuneServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.neptune()).thenReturn(neptune);
        when(neptune.dockerNetwork()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        BackendNetworks networks = mock(BackendNetworks.class);
        when(networks.network("neptune", Optional.empty()))
                .thenThrow(new IllegalStateException("Docker network floci-aws-backend-neptune exists"));
        NeptuneContainerManager manager = new NeptuneContainerManager(mock(ContainerBuilder.class), lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"), networks);

        assertThrows(IllegalStateException.class, () -> manager.start("cluster1", "tinkerpop/gremlin-server:3.7.3",
                NeptuneDbType.GREMLIN, "000000000000", "us-east-1", null));

        startWithSetup(verify(lifecycle, never()));
    }

    @Test
    void aNeo4jBackendFetchesNothingForLoadCsvAndRunsNoPlugin() {
        List<String> env = NeptuneContainerManager.backendEnv(NeptuneDbType.NEO4J);

        assertTrue(env.contains("NEO4J_AUTH=none"));
        // Every IPv4 and IPv6 address blocked for LOAD CSV, and no file URL read: Neptune's openCypher has neither.
        assertTrue(env.contains("NEO4J_internal_dbms_cypher__ip__blocklist=0.0.0.0/0,::/0"), env.toString());
        assertTrue(env.contains("NEO4J_dbms_security_allow__csv__import__from__file__urls=false"), env.toString());
        assertTrue(env.stream().noneMatch(variable -> variable.startsWith("NEO4J_PLUGINS")), env.toString());
    }

    // Catches: a setting Neo4j 5 does not declare, which stops the backend starting ("Unrecognized setting").
    @Test
    void everySettingANeo4jBackendIsGivenIsOneNeo4j5Declares() {
        // As Neo4j 5's source declares them: GraphDatabaseInternalSettings.cypher_ip_blocklist and
        // GraphDatabaseSettings.allow_file_urls.
        Set<String> declared = Set.of("internal.dbms.cypher_ip_blocklist", "dbms.security.allow_csv_import_from_file_urls");
        List<String> settings = new ArrayList<>();
        for (String variable : NeptuneContainerManager.backendEnv(NeptuneDbType.NEO4J)) {
            String name = variable.substring(0, variable.indexOf('='));
            // The image's entrypoint reads NEO4J_AUTH itself; it writes no setting.
            if (!name.equals("NEO4J_AUTH")) {
                settings.add(neo4jSetting(name));
            }
        }

        assertEquals(List.of("internal.dbms.cypher_ip_blocklist", "dbms.security.allow_csv_import_from_file_urls"),
                settings);
        assertTrue(declared.containsAll(settings), settings.toString());
    }

    @Test
    void theBackendPortIsPublishedOnLoopbackOnly() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.NeptuneServiceConfig limits = mock(EmulatorConfig.NeptuneServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.neptune()).thenReturn(limits);
        when(limits.dockerNetwork()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        NeptuneContainerManager manager = new NeptuneContainerManager(containerBuilder, lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"), mock(BackendNetworks.class));
        when(startWithSetup(lifecycle)).thenThrow(new IllegalStateException("stop once the spec is built"));

        assertThrows(IllegalStateException.class, () -> manager.start("cluster1", "tinkerpop/gremlin-server:3.7.3", NeptuneDbType.GREMLIN, "000000000000",
                "us-east-1", null));

        verify(builder).withLoopbackPortBinding(8182, 0);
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
        EmulatorConfig.NeptuneServiceConfig limits = mock(EmulatorConfig.NeptuneServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.neptune()).thenReturn(limits);
        when(limits.dockerNetwork()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        NeptuneContainerManager manager = new NeptuneContainerManager(containerBuilder, lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"), mock(BackendNetworks.class));
        when(limits.containerMemoryMb()).thenReturn(Optional.of(limit));
        when(limits.containerCpuUnits()).thenReturn(Optional.empty());

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> manager.start("cluster1", "tinkerpop/gremlin-server:3.7.3", NeptuneDbType.GREMLIN, "000000000000",
                "us-east-1", null));

        assertTrue(failure.getMessage().contains("container-memory-mb"), failure.getMessage());
        verify(lifecycle, never()).stopAndRemoveIfFlociCreatedExistsStrict(anyString(), anyInt(), anyBoolean(), any());
        verify(lifecycle, never()).createAndStartEphemeral(any(ContainerSpec.class));
    }

    /**
     * The setting the Neo4j 5 image's entrypoint writes for an environment variable: the {@code NEO4J_} prefix dropped,
     * each {@code _} a {@code .}, and each {@code __} a {@code _}.
     */
    private static String neo4jSetting(String variable) {
        return variable.substring("NEO4J_".length()).replace("_", ".").replace("..", "_");
    }
}
