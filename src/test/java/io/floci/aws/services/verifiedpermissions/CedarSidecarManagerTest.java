package io.floci.aws.services.verifiedpermissions;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.FlociSidecarManager;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerDetector;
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
import java.util.concurrent.atomic.AtomicInteger;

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
import static org.mockito.Mockito.when;

/**
 * What Verified Permissions gives the shared manager, and the network it places the sidecar on; the manager itself is
 * FlociSidecarManagerTest's.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CedarSidecarManagerTest {

    private static final String BACKEND_NETWORK = "floci-aws-backend-verifiedpermissions";

    private final EmulatorConfig.VerifiedPermissionsServiceConfig verifiedPermissions =
            mock(EmulatorConfig.VerifiedPermissionsServiceConfig.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class);
    private final EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
    private final ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final BackendNetworks networks = mock(BackendNetworks.class);
    private final CedarSidecarManager manager = manager(networks);
    private final AtomicInteger healthChecks = new AtomicInteger();
    private HttpServer fakeSidecar;

    @AfterEach
    void stopFakeSidecar() {
        if (fakeSidecar != null) {
            fakeSidecar.stop(0);
        }
    }

    @Test
    void theCedarImageAndUrlComeFromVerifiedPermissionsSettings() {
        when(verifiedPermissions.cedarImage()).thenReturn("floci/floci-sidecar-cedar:1.1.0");
        when(verifiedPermissions.cedarUrl()).thenReturn(Optional.of("http://cedar.internal:8180"));

        assertEquals("floci/floci-sidecar-cedar:1.1.0", manager.image());
        assertEquals(Optional.of("http://cedar.internal:8180"), manager.configuredUrl());
        assertEquals(new FlociSidecarManager.Sidecar("cedar", "Cedar", 8180,
                "FLOCI_SERVICES_VERIFIEDPERMISSIONS_CEDAR_IMAGE", "FLOCI_SERVICES_VERIFIEDPERMISSIONS_CEDAR_URL"),
                CedarSidecarManager.SIDECAR);
    }

    @Test
    void nativelyTheSidecarJoinsVerifiedPermissionsBackendNetworkWithThePortOnLoopbackOnly() {
        when(docker.network()).thenReturn(Optional.of("floci-shared"));
        when(networks.network("verifiedpermissions")).thenReturn(BACKEND_NETWORK);
        ContainerBuilder.Builder container = mock(ContainerBuilder.Builder.class, RETURNS_SELF);

        manager.place(container, CedarSidecarManager.SIDECAR.port());

        verify(container).withLabels(BackendNetworks.memberLabels("verifiedpermissions"));
        verify(container).withNetworkMode(BACKEND_NETWORK);
        verify(container).withLoopbackPortBinding(8180, 0);
        verify(container, never()).withDockerNetwork(any());
        verify(container, never()).withNetworkMode("floci-shared");
        verify(container, never()).withDynamicPort(anyInt());
        verify(container, never()).withPortBinding(anyInt(), anyInt());
        verify(container, never()).withExposedPort(anyInt());
    }

    @Test
    void inAContainerThePortIsOnlyExposedOnVerifiedPermissionsBackendNetwork() {
        when(docker.network()).thenReturn(Optional.of("floci-shared"));
        when(networks.network("verifiedpermissions")).thenReturn(BACKEND_NETWORK);
        when(networks.exposesOnlyToItsNetwork()).thenReturn(true);
        ContainerBuilder.Builder container = mock(ContainerBuilder.Builder.class, RETURNS_SELF);

        manager.place(container, CedarSidecarManager.SIDECAR.port());

        verify(container).withLabels(BackendNetworks.memberLabels("verifiedpermissions"));
        verify(container).withNetworkMode(BACKEND_NETWORK);
        verify(container).withExposedPort(8180);
        verify(container, never()).withDockerNetwork(any());
        verify(container, never()).withNetworkMode("floci-shared");
        verify(container, never()).withLoopbackPortBinding(anyInt(), anyInt());
        verify(container, never()).withDynamicPort(anyInt());
        verify(container, never()).withPortBinding(anyInt(), anyInt());
    }

    @Test
    void withBackendsOptedOntoTheDockerNetworkTheSidecarIsPlacedThere() {
        when(docker.network()).thenReturn(Optional.of("floci-shared"));
        when(docker.backendsOnDockerNetwork()).thenReturn(true);
        BackendNetworks optedIn = new BackendNetworks(config, lifecycleManager, mock(ContainerDetector.class),
                mock(CurrentContainerNetworkResolver.class));
        ContainerBuilder.Builder container = mock(ContainerBuilder.Builder.class, RETURNS_SELF);

        manager(optedIn).place(container, CedarSidecarManager.SIDECAR.port());

        verify(container).withNetworkMode("floci-shared");
        verify(container).withLoopbackPortBinding(8180, 0);
        verify(lifecycleManager, never()).getDockerClient();
    }

    @Test
    void flociReachesTheManagedSidecarAtItsAddressOnTheBackendNetwork() {
        when(docker.network()).thenReturn(Optional.of("floci-shared"));
        when(networks.network("verifiedpermissions")).thenReturn(BACKEND_NETWORK);
        when(networks.exposesOnlyToItsNetwork()).thenReturn(true);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(any())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("floci/floci-sidecar-cedar:1.1.0"));
        // The address the lifecycle manager resolves on the container's own network; a stand-in answers there.
        int port = startFakeSidecar();
        when(lifecycleManager.createAndStart(any())).thenReturn(
                new ContainerInfo("cedar-id", Map.of(8180, new EndpointInfo("127.0.0.1", port))));

        assertEquals("http://127.0.0.1:" + port, manager.ensureReady());

        assertTrue(healthChecks.get() > 0, "Floci reached the sidecar's health check there");
        verify(builder).withNetworkMode(BACKEND_NETWORK);
        verify(builder, never()).withDockerNetwork(any());
        // The network is made, or its mode changed, only once a stale sidecar under the name is gone.
        InOrder order = inOrder(lifecycleManager, networks);
        order.verify(lifecycleManager).removeIfExists("floci-aws-cedar");
        order.verify(networks).network("verifiedpermissions");
    }

    @Test
    void nativelyWithItsDockerDaemonOverSshNoSidecarIsStartedOnALoopbackItCannotReach() {
        when(lifecycleManager.loopbackPortsOutOfReach()).thenReturn(true);

        IllegalStateException refused = assertThrows(IllegalStateException.class, manager::beforeStart);

        assertTrue(refused.getMessage().contains(CedarSidecarManager.URL_ENV), refused.getMessage());
    }

    private CedarSidecarManager manager(BackendNetworks backendNetworks) {
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(config.services()).thenReturn(services);
        when(services.verifiedpermissions()).thenReturn(verifiedPermissions);
        when(config.docker()).thenReturn(docker);
        return new CedarSidecarManager(containerBuilder, lifecycleManager, config, JacksonConfig.jsonMapper(),
                backendNetworks);
    }

    private int startFakeSidecar() {
        try {
            fakeSidecar = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        fakeSidecar.createContext("/health", exchange -> {
            healthChecks.incrementAndGet();
            byte[] bytes = "{\"status\":\"ok\",\"name\":\"cedar\",\"version\":\"1.1.0\",\"contract\":\"1\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        fakeSidecar.start();
        return fakeSidecar.getAddress().getPort();
    }
}
