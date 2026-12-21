package io.floci.aws.services.aps;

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
 * What AMP gives the shared manager, and where it puts the sidecar's port; the manager itself is
 * FlociSidecarManagerTest's.
 */
class RcfSidecarManagerTest {

    private final EmulatorConfig.ApsServiceConfig aps = mock(EmulatorConfig.ApsServiceConfig.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class);
    private final EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final BackendNetworks networks = mock(BackendNetworks.class);
    private final RcfSidecarManager manager = manager();

    @Test
    void theRcfImageAndUrlComeFromAmpsSettings() {
        when(aps.rcfImage()).thenReturn("floci/floci-sidecar-rcf:0.2.0");
        when(aps.rcfUrl()).thenReturn(Optional.of("http://rcf.internal:8182"));

        assertEquals("floci/floci-sidecar-rcf:0.2.0", manager.image());
        assertEquals(Optional.of("http://rcf.internal:8182"), manager.configuredUrl());
        assertEquals(new FlociSidecarManager.Sidecar("rcf", "Random Cut Forest", 8182,
                "FLOCI_SERVICES_APS_RCF_IMAGE", "FLOCI_SERVICES_APS_RCF_URL"), RcfSidecarManager.SIDECAR);
    }

    @Test
    void nativelyThePortIsPublishedOnTheHostsLoopbackOnly() {
        when(docker.network()).thenReturn(Optional.of("floci-shared"));
        ContainerBuilder.Builder container = mock(ContainerBuilder.Builder.class, RETURNS_SELF);

        manager.place(container, RcfSidecarManager.SIDECAR.port());

        verify(container).withDockerNetwork(Optional.of("floci-shared"));
        verify(container).withLoopbackPortBinding(8182, 0);
        verify(container, never()).withDynamicPort(anyInt());
        verify(container, never()).withPortBinding(anyInt(), anyInt());
        verify(container, never()).withExposedPort(anyInt());
    }

    @Test
    void inAContainerThePortIsOnlyExposedOnTheSharedNetwork() {
        when(docker.network()).thenReturn(Optional.empty());
        when(networks.exposesOnlyToItsNetwork()).thenReturn(true);
        ContainerBuilder.Builder container = mock(ContainerBuilder.Builder.class, RETURNS_SELF);

        manager.place(container, RcfSidecarManager.SIDECAR.port());

        verify(container).withDockerNetwork(Optional.empty());
        verify(container).withExposedPort(8182);
        verify(container, never()).withLoopbackPortBinding(anyInt(), anyInt());
        verify(container, never()).withDynamicPort(anyInt());
        verify(container, never()).withPortBinding(anyInt(), anyInt());
    }

    @Test
    void nativelyWithItsDockerDaemonOverSshNoSidecarIsStartedOnALoopbackItCannotReach() {
        when(lifecycleManager.loopbackPortsOutOfReach()).thenReturn(true);

        IllegalStateException refused = assertThrows(IllegalStateException.class, manager::beforeStart);

        assertTrue(refused.getMessage().contains(RcfSidecarManager.URL_ENV), refused.getMessage());
    }

    private RcfSidecarManager manager() {
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(config.services()).thenReturn(services);
        when(services.aps()).thenReturn(aps);
        when(config.docker()).thenReturn(docker);
        return new RcfSidecarManager(mock(ContainerBuilder.class), lifecycleManager, config,
                JacksonConfig.jsonMapper(), networks);
    }
}
