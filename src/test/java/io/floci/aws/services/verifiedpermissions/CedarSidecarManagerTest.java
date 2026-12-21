package io.floci.aws.services.verifiedpermissions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.FlociSidecarManager;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What Verified Permissions gives the shared manager, and where it puts the sidecar's port; the manager itself is
 * FlociSidecarManagerTest's.
 */
class CedarSidecarManagerTest {

    private final EmulatorConfig.VerifiedPermissionsServiceConfig verifiedPermissions =
            mock(EmulatorConfig.VerifiedPermissionsServiceConfig.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class);
    private final EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final BackendNetworks networks = mock(BackendNetworks.class);
    private final CedarSidecarManager manager = manager();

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
    void nativelyThePortIsPublishedOnTheHostsLoopbackOnly() {
        when(docker.network()).thenReturn(Optional.of("floci-shared"));
        ContainerBuilder.Builder container = mock(ContainerBuilder.Builder.class, RETURNS_SELF);

        manager.place(container, CedarSidecarManager.SIDECAR.port());

        verify(container).withDockerNetwork(Optional.of("floci-shared"));
        verify(container).withLoopbackPortBinding(8180, 0);
        verify(container, never()).withDynamicPort(anyInt());
        verify(container, never()).withPortBinding(anyInt(), anyInt());
        verify(container, never()).withExposedPort(anyInt());
    }

    @Test
    void inAContainerThePortIsOnlyExposedOnTheSharedNetwork() {
        when(docker.network()).thenReturn(Optional.empty());
        when(networks.exposesOnlyToItsNetwork()).thenReturn(true);
        ContainerBuilder.Builder container = mock(ContainerBuilder.Builder.class, RETURNS_SELF);

        manager.place(container, CedarSidecarManager.SIDECAR.port());

        verify(container).withDockerNetwork(Optional.empty());
        verify(container).withExposedPort(8180);
        verify(container, never()).withLoopbackPortBinding(anyInt(), anyInt());
        verify(container, never()).withDynamicPort(anyInt());
        verify(container, never()).withPortBinding(anyInt(), anyInt());
    }

    @Test
    void nativelyWithItsDockerDaemonOverSshNoSidecarIsStartedOnALoopbackItCannotReach() {
        when(lifecycleManager.loopbackPortsOutOfReach()).thenReturn(true);

        IllegalStateException refused = assertThrows(IllegalStateException.class, manager::beforeStart);

        assertTrue(refused.getMessage().contains(CedarSidecarManager.URL_ENV), refused.getMessage());
    }

    private CedarSidecarManager manager() {
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(config.services()).thenReturn(services);
        when(services.verifiedpermissions()).thenReturn(verifiedPermissions);
        when(config.docker()).thenReturn(docker);
        return new CedarSidecarManager(mock(ContainerBuilder.class), lifecycleManager, config,
                JacksonConfig.jsonMapper(), networks);
    }
}
