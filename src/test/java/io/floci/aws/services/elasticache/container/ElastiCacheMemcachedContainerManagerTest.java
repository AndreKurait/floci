package io.floci.aws.services.elasticache.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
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
import org.mockito.Mockito;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ElastiCacheMemcachedContainerManagerTest {

    private static final Logger LOG = Logger.getLogger(ElastiCacheMemcachedContainerManagerTest.class);

    @Test
    void shutdownStopsTheContainersSideBySide() throws IOException {
        try (ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread acceptor = new Thread(() -> {
                for (int probe = 0; probe < 2; probe++) {
                    try (Socket socket = serverSocket.accept()) {
                        socket.getInputStream().read(new byte[1024]);
                        socket.getOutputStream().write("VERSION 1.6.0\r\n".getBytes(StandardCharsets.UTF_8));
                        socket.getOutputStream().flush();
                    } catch (IOException e) {
                        LOG.debugv(e, "Acceptor socket closed during test teardown");
                    }
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();
            ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
            Map<Integer, ContainerLifecycleManager.EndpointInfo> endpoints = Map.of(11211,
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
            ElastiCacheMemcachedContainerManager manager = new ElastiCacheMemcachedContainerManager(containerBuilder, lifecycleManager,
                    mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                    new RegionResolver("us-east-1", "000000000000"));
            manager.start("cluster-1", "memcached:1.6", "us-east-1");
            manager.start("cluster-2", "memcached:1.6", "us-east-1");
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
                    socket.getOutputStream().write("VERSION 1.6.0\r\n".getBytes(StandardCharsets.UTF_8));
                    socket.getOutputStream().flush();
                } catch (IOException e) {
                    LOG.debugv(e, "Acceptor socket closed during test teardown");
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();

            ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
            when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo(
                    "container-id", Map.of(11211,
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

            ElastiCacheMemcachedContainerManager manager = new ElastiCacheMemcachedContainerManager(
                    containerBuilder, lifecycleManager, mock(ContainerLogStreamer.class),
                    mock(ContainerDetector.class), config, regionResolver);

            manager.start("my-cluster", "memcached:1.6", "eu-west-1");

            verify(builder).withLabels(Map.of(
                    "io.floci", "aws",
                    "io.floci.service", "elasticache",
                    "io.floci.resource-id", "my-cluster",
                    "io.floci.account", "000000000000",
                    "io.floci.region", "eu-west-1",
                    "io.floci.owner", ContainerStorageHelper.ownerIdentity(config)));
            verify(lifecycleManager).removeIfFlociCreatedExistsStrict(
                    eq("floci-aws-memcached-my-cluster"), eq(true), any());
            verify(lifecycleManager, never()).removeIfExists(anyString());
        }
    }

    /**
     * A container that exited before its port binding was read is handed another server's address, and that
     * server answers the readiness probe. Its answer must not make the start a success.
     */
    @Test
    void aStartIsNotReadyOnTheAnswerOfAnotherServerWhenItsContainerHasExited() throws IOException {
        try (ServerSocket other = versionBackend()) {
            ElastiCacheMemcachedContainerManager manager = managerOver(mock(ContainerLifecycleManager.class),
                    other.getLocalPort(), ContainerLiveness.NOT_RUNNING);

            RuntimeException failure = assertThrows(RuntimeException.class,
                    () -> manager.start("my-cluster", "memcached:1.6", "us-east-1"));

            assertTrue(failure.getMessage().contains("exited before it was ready"), failure.getMessage());
        }
    }

    @Test
    void aStartOnARunningContainerThatAnswersIsReady() throws IOException {
        try (ServerSocket backend = versionBackend()) {
            ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
            ElastiCacheMemcachedContainerManager manager = managerOver(lifecycleManager, backend.getLocalPort(),
                    ContainerLiveness.RUNNING);

            ElastiCacheContainerHandle handle = manager.start("my-cluster", "memcached:1.6", "us-east-1");

            assertEquals(backend.getLocalPort(), handle.getPort());
            verify(lifecycleManager, Mockito.atLeastOnce()).probeContainer("container-id");
        }
    }

    /** A loopback server that answers one {@code version} probe like a Memcached. */
    private static ServerSocket versionBackend() throws IOException {
        ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread acceptor = new Thread(() -> {
            try (Socket socket = serverSocket.accept()) {
                socket.getInputStream().read(new byte[1024]);
                socket.getOutputStream().write("VERSION 1.6.0\r\n".getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
            } catch (IOException e) {
                LOG.debugv(e, "Acceptor socket closed during test teardown");
            }
        });
        acceptor.setDaemon(true);
        acceptor.start();
        return serverSocket;
    }

    /** The manager over a mocked daemon whose container, {@code container-id}, is reached at {@code port}. */
    private static ElastiCacheMemcachedContainerManager managerOver(ContainerLifecycleManager lifecycleManager,
                                                                    int port, ContainerLiveness liveness) {
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(11211, new ContainerLifecycleManager.EndpointInfo("127.0.0.1", port))));
        when(lifecycleManager.probeContainer("container-id")).thenReturn(liveness);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().elasticache().dockerNetwork()).thenReturn(Optional.empty());
        return new ElastiCacheMemcachedContainerManager(containerBuilder, lifecycleManager,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theCachePortIsOnlyOnItsNetworkExactlyWhenFlociRunsInAContainer(boolean inContainer) {
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(inContainer);
        ElastiCacheMemcachedContainerManager manager = new ElastiCacheMemcachedContainerManager(
                mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class), mock(ContainerLogStreamer.class),
                containerDetector, mock(EmulatorConfig.class), mock(RegionResolver.class));

        assertEquals(inContainer, manager.exposesOnlyToItsNetwork());
    }

    @Test
    void startRefusesANameHeldByAContainerFlociDidNotCreate() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        doThrow(new IllegalStateException("name held by a container Floci did not create")).when(lifecycleManager)
                .removeIfFlociCreatedExistsStrict(eq("floci-aws-memcached-my-cluster"), eq(true), any());
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getDefaultRegion()).thenReturn("us-east-1");
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(config.services()).thenReturn(services);
        when(services.elasticache()).thenReturn(mock(EmulatorConfig.ElastiCacheServiceConfig.class));
        ElastiCacheMemcachedContainerManager manager = new ElastiCacheMemcachedContainerManager(
                mock(ContainerBuilder.class), lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), config, regionResolver);

        assertThrows(IllegalStateException.class, () -> manager.start("my-cluster", "memcached:1.6", "us-east-1"));

        verify(lifecycleManager, never()).removeIfExists(anyString());
        verify(lifecycleManager, never()).createAndStartEphemeral(any());
    }

    @Test
    void tryStartRethrowsWhenDaemonBecomesUnreachableAfterContainerWasCreated() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(11211,
                        new ContainerLifecycleManager.EndpointInfo("127.0.0.1", 11211))));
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

        ElastiCacheMemcachedContainerManager manager = new ElastiCacheMemcachedContainerManager(
                containerBuilder, lifecycleManager, logStreamer, mock(ContainerDetector.class),
                config, mock(RegionResolver.class));

        assertThrows(IllegalStateException.class, () -> manager.tryStart("my-cluster", "memcached:1.6", "us-east-1"));

        // With the container's anonymous volumes, which nothing else would ever remove.
        verify(lifecycleManager).stopAndConfirmRemoved(eq("container-id"), any(), eq(5), eq(true));
        verify(lifecycleManager, never()).stopAndRemove(anyString(), any());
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
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getDefaultRegion()).thenReturn("us-east-1");
        ElastiCacheMemcachedContainerManager manager = new ElastiCacheMemcachedContainerManager(containerBuilder,
                lifecycle, mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config, regionResolver);
        when(limits.containerMemoryMb()).thenReturn(bounded ? Optional.of(384) : Optional.empty());
        when(limits.containerCpuUnits()).thenReturn(bounded ? Optional.of(256) : Optional.empty());
        when(lifecycle.createAndStartEphemeral(any())).thenThrow(new IllegalStateException("stop once the spec is built"));

        assertThrows(IllegalStateException.class, () -> manager.start("my-cluster", "memcached:1.6", "us-east-1"));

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
        EmulatorConfig.ElastiCacheServiceConfig limits = mock(EmulatorConfig.ElastiCacheServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.elasticache()).thenReturn(limits);
        when(limits.dockerNetwork()).thenReturn(Optional.empty());
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getDefaultRegion()).thenReturn("us-east-1");
        ElastiCacheMemcachedContainerManager manager = new ElastiCacheMemcachedContainerManager(containerBuilder,
                lifecycle, mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config, regionResolver);
        when(limits.containerMemoryMb()).thenReturn(Optional.of(limit));
        when(limits.containerCpuUnits()).thenReturn(Optional.empty());

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> manager.start("my-cluster", "memcached:1.6", "us-east-1"));

        assertTrue(failure.getMessage().contains("container-memory-mb"), failure.getMessage());
        verify(lifecycle, never()).removeIfFlociCreatedExistsStrict(anyString(), Mockito.anyBoolean(), any());
        verify(lifecycle, never()).createAndStartEphemeral(any());
    }
}
