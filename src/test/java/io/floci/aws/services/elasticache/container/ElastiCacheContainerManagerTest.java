package io.floci.aws.services.elasticache.container;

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
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.SideBySideStops;
import io.floci.core.docker.ContainerDetector;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ElastiCacheContainerManagerTest {

    private static final Logger LOG = Logger.getLogger(ElastiCacheContainerManagerTest.class);

    @Test
    void stopByGroupIdRemovesOnlyAContainerFlociCreatedWhenNothingRegistered() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        ElastiCacheContainerManager manager = new ElastiCacheContainerManager(
                mock(ContainerBuilder.class), lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), mock(EmulatorConfig.class), mock(RegionResolver.class),
                mock(BackendNetworks.class));

        // No container was ever registered for this id (e.g. it failed before registration).
        // Rollback still looks under the deterministic name, but removes only a container whose
        // labels show this Floci created it, by its inspected ID.
        manager.stopByGroupId("my-group");

        verify(lifecycleManager).removeIfFlociCreatedExistsStrict(eq("floci-aws-valkey-my-group"), eq(true), any());
        verify(lifecycleManager, never()).removeIfExists(anyString());
    }

    @Test
    void stopByGroupIdKeepsAContainerFlociDidNotCreate() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        doThrow(new IllegalStateException("name held by a container Floci did not create")).when(lifecycleManager)
                .removeIfFlociCreatedExistsStrict(eq("floci-aws-valkey-my-group"), eq(true), any());
        ElastiCacheContainerManager manager = new ElastiCacheContainerManager(
                mock(ContainerBuilder.class), lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), mock(EmulatorConfig.class), mock(RegionResolver.class),
                mock(BackendNetworks.class));

        // A rollback keeps the foreign container and does not turn the refusal into a new failure.
        assertDoesNotThrow(() -> manager.stopByGroupId("my-group"));

        verify(lifecycleManager, never()).removeIfExists(anyString());
    }

    @Test
    void startRefusesANameHeldByAContainerFlociDidNotCreate() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        doThrow(new IllegalStateException("name held by a container Floci did not create")).when(lifecycleManager)
                .removeIfFlociCreatedExistsStrict(eq("floci-aws-valkey-my-group"), eq(true), any());
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(config.services()).thenReturn(services);
        when(services.elasticache()).thenReturn(mock(EmulatorConfig.ElastiCacheServiceConfig.class));
        ElastiCacheContainerManager manager = new ElastiCacheContainerManager(
                mock(ContainerBuilder.class), lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), config, mock(RegionResolver.class), mock(BackendNetworks.class));

        assertThrows(IllegalStateException.class, () -> manager.start("my-group", "valkey/valkey:7.2", "us-east-1"));

        verify(lifecycleManager, never()).removeIfExists(anyString());
        verify(lifecycleManager, never()).createAndStartEphemeral(any());
    }

    @Test
    void shutdownStopsTheContainersSideBySide() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread acceptor = new Thread(() -> {
                for (int probe = 0; probe < 2; probe++) {
                    try (Socket socket = serverSocket.accept()) {
                        socket.getInputStream().read(new byte[1024]);
                        socket.getOutputStream().write("+PONG\r\n".getBytes(StandardCharsets.UTF_8));
                        socket.getOutputStream().flush();
                    } catch (IOException e) {
                        LOG.debugv(e, "Acceptor socket closed during test teardown");
                    }
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();
            ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
            Map<Integer, ContainerLifecycleManager.EndpointInfo> endpoints = Map.of(6379,
                    new ContainerLifecycleManager.EndpointInfo("127.0.0.1", serverSocket.getLocalPort()));
            when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                    new ContainerLifecycleManager.ContainerInfo("container-1", endpoints),
                    new ContainerLifecycleManager.ContainerInfo("container-2", endpoints));
            ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
            ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
            when(containerBuilder.newContainer(anyString())).thenReturn(builder);
            when(builder.build()).thenReturn(new ContainerSpec("test-image"));
            EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
            when(config.services().elasticache().dockerNetwork()).thenReturn(Optional.empty());
            ElastiCacheContainerManager manager = new ElastiCacheContainerManager(containerBuilder, lifecycleManager,
                    mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                    new RegionResolver("us-east-1", "000000000000"), mock(BackendNetworks.class));
            manager.start("group-1", "valkey/valkey:7.2", "us-east-1");
            manager.start("group-2", "valkey/valkey:7.2", "us-east-1");
            SideBySideStops stops = new SideBySideStops(2);
            when(lifecycleManager.stopAndConfirmRemoved(any(), any(), anyInt(), anyBoolean())).thenAnswer(stops);

            manager.stopAll();

            stops.assertBegunTogether();
            verify(lifecycleManager).stopAndConfirmRemoved(eq("container-1"), any(), eq(5), eq(true));
            verify(lifecycleManager).stopAndConfirmRemoved(eq("container-2"), any(), eq(5), eq(true));
        }
    }

    @Test
    void startLabelsContainerWithResourceIdentity() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread acceptor = new Thread(() -> {
                try (Socket socket = serverSocket.accept()) {
                    socket.getInputStream().read(new byte[1024]);
                    socket.getOutputStream().write("+PONG\r\n".getBytes(StandardCharsets.UTF_8));
                    socket.getOutputStream().flush();
                } catch (IOException e) {
                    LOG.debugv(e, "Acceptor socket closed during test teardown");
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();

            ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
            when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo(
                    "container-id", Map.of(6379,
                            new ContainerLifecycleManager.EndpointInfo(
                                    "127.0.0.1", serverSocket.getLocalPort()))));

            ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
            ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
            when(containerBuilder.newContainer(anyString())).thenReturn(builder);
            when(builder.build()).thenReturn(new ContainerSpec("test-image"));

            EmulatorConfig config = mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
            EmulatorConfig.ElastiCacheServiceConfig elasticache = mock(EmulatorConfig.ElastiCacheServiceConfig.class);
            when(config.services()).thenReturn(services);
            when(services.elasticache()).thenReturn(elasticache);
            when(elasticache.dockerNetwork()).thenReturn(Optional.empty());

            RegionResolver regionResolver = mock(RegionResolver.class);
            when(regionResolver.getDefaultAccountId()).thenReturn("000000000000");
            when(regionResolver.getDefaultRegion()).thenReturn("us-east-1");

            ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
            BackendNetworks networks = mock(BackendNetworks.class);
            when(networks.network("elasticache", Optional.empty())).thenReturn("floci-aws-backend-elasticache");
            ElastiCacheContainerManager manager = new ElastiCacheContainerManager(containerBuilder, lifecycleManager,
                    logStreamer, mock(ContainerDetector.class), config, regionResolver, networks);

            // The group's region, not the default, names the container and receives its logs.
            manager.start("my-group", "valkey/valkey:7.2", "eu-west-1");
            // Its address there is the one the cluster's nodes meet each other at.
            verify(lifecycleManager).resolveContainerNetworkIp("container-id", "floci-aws-backend-elasticache");

            verify(builder).withLabels(Map.of(
                    "io.floci", "aws",
                    "io.floci.service", "elasticache",
                    "io.floci.resource-id", "my-group",
                    "io.floci.account", "000000000000",
                    "io.floci.region", "eu-west-1",
                    "io.floci.owner", ContainerStorageHelper.ownerIdentity(config),
                    BackendNetworks.MEMBER_LABEL, "elasticache"));
            verify(lifecycleManager).removeIfFlociCreatedExistsStrict(
                    eq("floci-aws-valkey-my-group"), eq(true), any());
            verify(lifecycleManager, never()).removeIfExists(anyString());
            verify(logStreamer).attachPolledForAccount(eq("000000000000"), eq("container-id"), anyString(), any(),
                    eq("eu-west-1"), anyString());
        }
    }

    @Test
    void tryStartRethrowsWhenDaemonBecomesUnreachableAfterContainerWasCreated() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(6379,
                        new ContainerLifecycleManager.EndpointInfo("127.0.0.1", 6379))));
        when(lifecycleManager.isDockerReachable()).thenReturn(false);
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        when(logStreamer.attachPolledForAccount(any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("log attach failed after daemon went away"));

        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));

        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.ElastiCacheServiceConfig elasticache = mock(EmulatorConfig.ElastiCacheServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.elasticache()).thenReturn(elasticache);
        when(elasticache.dockerNetwork()).thenReturn(Optional.empty());

        ElastiCacheContainerManager manager = new ElastiCacheContainerManager(containerBuilder, lifecycleManager,
                logStreamer, mock(ContainerDetector.class), config, mock(RegionResolver.class),
                mock(BackendNetworks.class));

        assertThrows(IllegalStateException.class, () -> manager.tryStart("my-group", "valkey/valkey:7.2", "us-east-1"));

        // With the container's anonymous volumes, which nothing else would ever remove.
        verify(lifecycleManager).stopAndConfirmRemoved(eq("container-id"), any(), eq(5), eq(true));
        verify(lifecycleManager, never()).stopAndRemove(anyString(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "ops-network"})
    void theBackendJoinsElastiCachesOwnNetworkAsItsMemberUnlessTheKeyNamesAnother(String configured) {
        Optional<String> key = configured.isEmpty() ? Optional.empty() : Optional.of(configured);
        String expected = configured.isEmpty() ? "floci-aws-backend-elasticache" : configured;
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.ElastiCacheServiceConfig elasticache = mock(EmulatorConfig.ElastiCacheServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.elasticache()).thenReturn(elasticache);
        when(elasticache.dockerNetwork()).thenReturn(key);
        BackendNetworks networks = mock(BackendNetworks.class);
        when(networks.network("elasticache", key)).thenReturn(expected);
        when(lifecycle.createAndStartEphemeral(any())).thenThrow(new IllegalStateException("stop once the spec is built"));
        ElastiCacheContainerManager manager = new ElastiCacheContainerManager(containerBuilder, lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config, mock(RegionResolver.class),
                networks);

        assertThrows(IllegalStateException.class, () -> manager.start("my-group", "valkey/valkey:7.2", "us-east-1"));

        verify(builder).withNetworkMode(expected);
        verify(builder, never()).withDockerNetwork(any());
        verify(builder).withLabels(argThat(labels -> "elasticache".equals(labels.get(BackendNetworks.MEMBER_LABEL))));
        // The network is made, or its mode changed, only once the stale container under the name is gone.
        InOrder order = inOrder(lifecycle, networks);
        order.verify(lifecycle).removeIfFlociCreatedExistsStrict(eq("floci-aws-valkey-my-group"), eq(true), any());
        order.verify(networks).network("elasticache", key);
    }

    @Test
    void aBackendNetworkThatCannotBeUsedFailsTheStartBeforeAContainerIsCreated() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.ElastiCacheServiceConfig elasticache = mock(EmulatorConfig.ElastiCacheServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.elasticache()).thenReturn(elasticache);
        when(elasticache.dockerNetwork()).thenReturn(Optional.empty());
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        BackendNetworks networks = mock(BackendNetworks.class);
        when(networks.network("elasticache", Optional.empty()))
                .thenThrow(new IllegalStateException("Docker network floci-aws-backend-elasticache exists"));
        ElastiCacheContainerManager manager = new ElastiCacheContainerManager(mock(ContainerBuilder.class), lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config, mock(RegionResolver.class),
                networks);

        assertThrows(IllegalStateException.class, () -> manager.start("my-group", "valkey/valkey:7.2", "us-east-1"));

        verify(lifecycle, never()).createAndStartEphemeral(any());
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
        EmulatorConfig.ElastiCacheServiceConfig limits = mock(EmulatorConfig.ElastiCacheServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.elasticache()).thenReturn(limits);
        when(limits.dockerNetwork()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        ElastiCacheContainerManager manager = new ElastiCacheContainerManager(containerBuilder, lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config, mock(RegionResolver.class),
                mock(BackendNetworks.class));
        when(limits.containerMemoryMb()).thenReturn(bounded ? Optional.of(384) : Optional.empty());
        when(limits.containerCpuUnits()).thenReturn(bounded ? Optional.of(256) : Optional.empty());
        when(lifecycle.createAndStartEphemeral(any())).thenThrow(new IllegalStateException("stop once the spec is built"));

        assertThrows(IllegalStateException.class, () -> manager.start("my-group", "valkey/valkey:7.2", "us-east-1"));

        if (bounded) {
            verify(builder).withMemoryMb(384);
            verify(builder).withCpuUnits(256);
        } else {
            verify(builder, never()).withMemoryMb(anyInt());
            verify(builder, never()).withCpuUnits(anyInt());
        }
    }
    /** Only Floci's own proxy dials the Valkey backend, so its port never leaves the host's loopback address. */
    @Test
    void theBackendPortIsPublishedOnLoopbackOnly() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.ElastiCacheServiceConfig limits = mock(EmulatorConfig.ElastiCacheServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.elasticache()).thenReturn(limits);
        when(limits.dockerNetwork()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        ElastiCacheContainerManager manager = new ElastiCacheContainerManager(containerBuilder, lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config, mock(RegionResolver.class),
                mock(BackendNetworks.class));
        when(lifecycle.createAndStartEphemeral(any())).thenThrow(new IllegalStateException("stop once the spec is built"));

        assertThrows(IllegalStateException.class, () -> manager.start("my-group", "valkey/valkey:7.2", "us-east-1"));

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
        EmulatorConfig.ElastiCacheServiceConfig limits = mock(EmulatorConfig.ElastiCacheServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.elasticache()).thenReturn(limits);
        when(limits.dockerNetwork()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        ElastiCacheContainerManager manager = new ElastiCacheContainerManager(containerBuilder, lifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config, mock(RegionResolver.class),
                mock(BackendNetworks.class));
        when(limits.containerMemoryMb()).thenReturn(Optional.of(limit));
        when(limits.containerCpuUnits()).thenReturn(Optional.empty());

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> manager.start("my-group", "valkey/valkey:7.2", "us-east-1"));

        assertTrue(failure.getMessage().contains("container-memory-mb"), failure.getMessage());
        verify(lifecycle, never()).removeIfFlociCreatedExistsStrict(anyString(), Mockito.anyBoolean(), any());
        verify(lifecycle, never()).createAndStartEphemeral(any());
    }

    private static final String SNAPSHOT =
            Base64.getEncoder().encodeToString("REDIS0011".getBytes(StandardCharsets.UTF_8));

    /**
     * The manager over a mocked daemon whose container is {@code container-id}, reached at the fake backend
     * on {@code port}, in the state {@code liveness} reports.
     */
    private static ElastiCacheContainerManager managerOver(ContainerLifecycleManager lifecycleManager, int port,
                                                            ContainerLiveness liveness) {
        ContainerLifecycleManager.ContainerInfo info = new ContainerLifecycleManager.ContainerInfo("container-id",
                Map.of(6379, new ContainerLifecycleManager.EndpointInfo("127.0.0.1", port)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);
        // The snapshot is placed in the container once it is created and before it starts.
        when(lifecycleManager.getDockerClient()).thenReturn(mock(DockerClient.class, RETURNS_DEEP_STUBS));
        when(lifecycleManager.createAndStartEphemeral(any(), isNull(), any())).thenAnswer(call -> {
            Consumer<String> beforeStart = call.getArgument(2);
            beforeStart.accept("container-id");
            return info;
        });
        when(lifecycleManager.probeContainer("container-id")).thenReturn(liveness);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().elasticache().dockerNetwork()).thenReturn(Optional.empty());
        when(config.services().elasticache().shellLessBackendDbfilename()).thenReturn("dump.rdb");
        return new ElastiCacheContainerManager(containerBuilder, lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), config, new RegionResolver("us-east-1", "000000000000"),
                mock(BackendNetworks.class));
    }

    private static ElastiCacheContainerHandle start(ElastiCacheContainerManager manager, boolean withSnapshot) {
        return withSnapshot
                ? manager.start("group-1", "valkey/valkey:7.2", List.of(), "us-east-1", SNAPSHOT)
                : manager.start("group-1", "valkey/valkey:7.2", "us-east-1");
    }

    /**
     * A container that exited before its port binding was read is handed another cache's address, and that server
     * answers the readiness probe. Its answer must not make the start a success.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aStartIsNotReadyOnTheAnswerOfAnotherServerWhenItsContainerHasExited(boolean withSnapshot)
            throws IOException {
        try (FakeValkey other = new FakeValkey()) {
            ElastiCacheContainerManager manager = managerOver(mock(ContainerLifecycleManager.class), other.port(),
                    ContainerLiveness.NOT_RUNNING);

            RuntimeException failure = assertThrows(RuntimeException.class, () -> start(manager, withSnapshot));

            assertTrue(failure.getMessage().contains("exited before it was ready"), failure.getMessage());
            assertEquals(withSnapshot, failure instanceof ElastiCacheContainerManager.SnapshotRestoreException);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aStartOnARunningContainerThatAnswersIsReady(boolean withSnapshot) throws IOException {
        try (FakeValkey backend = new FakeValkey()) {
            ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
            ElastiCacheContainerManager manager = managerOver(lifecycleManager, backend.port(),
                    ContainerLiveness.RUNNING);

            ElastiCacheContainerHandle handle = start(manager, withSnapshot);

            assertEquals(backend.port(), handle.getPort());
            verify(lifecycleManager, Mockito.atLeastOnce()).probeContainer("container-id");
        }
    }

    /** A server that answers like a Valkey with a loaded snapshot: PING, and the {@code dir} and {@code dbfilename}. */
    private static final class FakeValkey implements AutoCloseable {
        private final ServerSocket server;

        FakeValkey() throws IOException {
            server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread acceptor = new Thread(this::serve, "fake-valkey");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() {
            return server.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            server.close();
        }

        private void serve() {
            while (!server.isClosed()) {
                try (Socket socket = server.accept()) {
                    answer(socket);
                } catch (IOException e) {
                    LOG.debugv(e, "The fake backend's connection ended");
                }
            }
        }

        private static void answer(Socket socket) throws IOException {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            List<String> command = readCommand(in);
            while (command != null) {
                out.write(reply(command).getBytes(StandardCharsets.UTF_8));
                out.flush();
                command = readCommand(in);
            }
        }

        private static List<String> readCommand(InputStream in) throws IOException {
            String header = readLine(in);
            if (header == null) {
                return null;
            }
            int count = Integer.parseInt(header.substring(1));
            List<String> command = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                int length = Integer.parseInt(readLine(in).substring(1));
                command.add(new String(in.readNBytes(length), StandardCharsets.UTF_8));
                in.readNBytes(2);
            }
            return command;
        }

        private static String readLine(InputStream in) throws IOException {
            int next = in.read();
            if (next == -1) {
                return null;
            }
            StringBuilder line = new StringBuilder();
            while (next != -1 && next != '\n') {
                if (next != '\r') {
                    line.append((char) next);
                }
                next = in.read();
            }
            return line.toString();
        }

        private static String reply(List<String> command) {
            if ("PING".equals(command.get(0).toUpperCase(Locale.ROOT))) {
                return "+PONG\r\n";
            }
            if ("CONFIG".equals(command.get(0).toUpperCase(Locale.ROOT)) && command.size() == 3) {
                String parameter = command.get(2);
                String value = "dir".equals(parameter) ? "/" : "dump.rdb";
                return "*2\r\n$" + parameter.length() + "\r\n" + parameter + "\r\n$" + value.length() + "\r\n"
                        + value + "\r\n";
            }
            return "-ERR unknown command\r\n";
        }
    }
}
