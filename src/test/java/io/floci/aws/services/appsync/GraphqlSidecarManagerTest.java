package io.floci.aws.services.appsync;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.FlociSidecarManager;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.InOrder;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * What AppSync gives the shared manager, and the network it places the sidecar on; the manager itself is
 * FlociSidecarManagerTest's.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class GraphqlSidecarManagerTest {

    private final ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final EmulatorConfig.AppSyncServiceConfig appSync = mock(EmulatorConfig.AppSyncServiceConfig.class);
    private final BackendNetworks networks = mock(BackendNetworks.class);
    private String apiHost = "0.0.0.0";
    private HttpServer fakeSidecar;
    private final GraphqlSidecarManager manager = new GraphqlSidecarManager(containerBuilder, lifecycleManager,
            config(appSync), JacksonConfig.jsonMapper(), networks, () -> apiHost);

    @AfterEach
    void stopFakeSidecar() {
        if (fakeSidecar != null) {
            fakeSidecar.stop(0);
        }
    }

    @Test
    void theGraphqlImageAndUrlComeFromAppSyncSettings() {
        when(appSync.graphqlImage()).thenReturn("floci/floci-sidecar-graphql:0.2.1");
        when(appSync.graphqlUrl()).thenReturn(Optional.of("http://graphql.internal:8181"));

        assertEquals("floci/floci-sidecar-graphql:0.2.1", manager.image());
        assertEquals(Optional.of("http://graphql.internal:8181"), manager.configuredUrl());
        assertEquals(new FlociSidecarManager.Sidecar("graphql", "GraphQL", 8181,
                "FLOCI_SERVICES_APPSYNC_GRAPHQL_IMAGE", "FLOCI_SERVICES_APPSYNC_GRAPHQL_URL"),
                GraphqlSidecarManager.SIDECAR);
    }

    @Test
    void theContainerGetsARouteToTheHostForTheSidecarsResolverCallbacks() {
        ContainerBuilder.Builder container = mock(ContainerBuilder.Builder.class, RETURNS_SELF);

        manager.customize(container);

        verify(container).withHostDockerInternalOnLinux();
    }

    @Test
    void nativelyTheSidecarJoinsAppSyncsBackendNetworkOnLoopbackAndCallsBackAsEveryContainerDoes() {
        when(appSync.graphqlDockerNetwork()).thenReturn(Optional.empty());
        when(networks.network("appsync", Optional.empty())).thenReturn("floci-aws-backend-appsync");
        ContainerBuilder.Builder builder = managedStart();

        manager.ensureReady();

        verify(builder).withNetworkMode("floci-aws-backend-appsync");
        verify(builder).withLabels(BackendNetworks.memberLabels("appsync"));
        verify(builder).withLoopbackPortBinding(8181, 0);
        verify(builder, never()).withExposedPort(anyInt());
        verify(builder, never()).withDynamicPort(anyInt());
        verify(builder, never()).withDockerNetwork(any());
        assertTrue(manager.callbackHost().isEmpty(), "natively it reaches Floci as every container does");
        // The network is made, or its mode changed, only once a stale sidecar under the name is gone.
        InOrder order = inOrder(lifecycleManager, networks);
        order.verify(lifecycleManager).removeIfExists("floci-aws-graphql");
        order.verify(networks).network("appsync", Optional.empty());
    }

    @Test
    void inAContainerTheSidecarIsReachedOnItsNetworkAndCallsFlociBackThere() {
        when(appSync.graphqlDockerNetwork()).thenReturn(Optional.empty());
        when(networks.exposesOnlyToItsNetwork()).thenReturn(true);
        when(networks.joinsBackendNetwork(any())).thenReturn(true);
        when(networks.network("appsync", Optional.empty())).thenReturn("floci-aws-backend-appsync");
        when(networks.flociAddressOn("floci-aws-backend-appsync")).thenReturn(Optional.of("172.30.0.2"));
        ContainerBuilder.Builder builder = managedStart();

        manager.ensureReady();

        verify(builder).withExposedPort(8181);
        verify(builder, never()).withLoopbackPortBinding(anyInt(), anyInt());
        verify(builder, never()).withDynamicPort(anyInt());
        assertEquals(Optional.of("172.30.0.2"), manager.callbackHost());
        manager.stopManagedContainers();
        assertTrue(manager.callbackHost().isEmpty(), "a stopped sidecar has no callback host");
    }

    @Test
    void inAContainerWithItsApiOnOneAddressTheStartFailsClosedNamingTheWaysOut() {
        apiHost = "172.19.0.5";
        when(appSync.graphqlDockerNetwork()).thenReturn(Optional.empty());
        when(networks.exposesOnlyToItsNetwork()).thenReturn(true);
        when(networks.joinsBackendNetwork(any())).thenReturn(true);

        IllegalStateException failure = assertThrows(IllegalStateException.class, manager::ensureReady);

        assertTrue(failure.getMessage().contains("graphql-docker-network")
                && failure.getMessage().contains("graphql-url"), failure.getMessage());
        verify(networks, never()).network(any(), any());
        verifyNoInteractions(containerBuilder, lifecycleManager);
    }

    @Test
    void theGraphqlDockerNetworkKeyPlacesItElsewhereAndKeepsTheUsualCallback() {
        apiHost = "172.19.0.5";
        when(appSync.graphqlDockerNetwork()).thenReturn(Optional.of("compose_default"));
        when(networks.exposesOnlyToItsNetwork()).thenReturn(true);
        when(networks.network("appsync", Optional.of("compose_default"))).thenReturn("compose_default");
        ContainerBuilder.Builder builder = managedStart();

        manager.ensureReady();

        verify(builder).withNetworkMode("compose_default");
        assertTrue(manager.callbackHost().isEmpty());
        verify(networks, never()).flociAddressOn(any());
    }

    @Test
    void inAContainerOnHostNetworkingTheSidecarCallsBackAsNativelyWhateverTheApiHost() {
        apiHost = "127.0.0.1";
        when(appSync.graphqlDockerNetwork()).thenReturn(Optional.empty());
        // In a container, so only exposed; but on host networking, so Floci does not join the network.
        when(networks.exposesOnlyToItsNetwork()).thenReturn(true);
        when(networks.joinsBackendNetwork(any())).thenReturn(false);
        when(networks.network("appsync", Optional.empty())).thenReturn("floci-aws-backend-appsync");
        ContainerBuilder.Builder builder = managedStart();

        manager.ensureReady();

        verify(builder).withNetworkMode("floci-aws-backend-appsync");
        verify(builder).withExposedPort(8181);
        // The host's routes carry the sidecar's callbacks, as natively.
        assertTrue(manager.callbackHost().isEmpty());
        verify(networks, never()).flociAddressOn(any());
    }

    /** A managed start against a fake sidecar that answers its health check. */
    private ContainerBuilder.Builder managedStart() {
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(any())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("floci/floci-sidecar-graphql:0.2.1"));
        String url = startFakeSidecar(200,
                "{\"status\":\"ok\",\"name\":\"graphql\",\"version\":\"0.2.1\",\"contract\":\"1\"}");
        int port = Integer.parseInt(url.substring(url.lastIndexOf(':') + 1));
        when(lifecycleManager.createAndStart(any())).thenReturn(
                new ContainerInfo("graphql-id", Map.of(8181, new EndpointInfo("127.0.0.1", port))));
        return builder;
    }

    private static EmulatorConfig config(EmulatorConfig.AppSyncServiceConfig appSync) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(config.services()).thenReturn(services);
        when(services.appsync()).thenReturn(appSync);
        return config;
    }

    private String startFakeSidecar(int status, String healthBody) {
        try {
            fakeSidecar = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        fakeSidecar.createContext("/health", exchange -> {
            byte[] bytes = healthBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        fakeSidecar.start();
        return "http://127.0.0.1:" + fakeSidecar.getAddress().getPort();
    }
}
