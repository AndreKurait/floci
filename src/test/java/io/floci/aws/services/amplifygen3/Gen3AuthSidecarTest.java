package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The networks the sign-in container is on. The databases of the backends trust every connection on the first. */
class Gen3AuthSidecarTest {

    private static final String BACKENDS = "floci-aws-backend-amplifygen3";
    private static final String WAY_OUT = "floci-aws-backend-amplifygen3-publish";
    private static final int PORT = Gen3AuthSidecar.SIDECAR.port();

    private final BackendNetworks networks = mock(BackendNetworks.class);
    private final EmbeddedDnsServer dns = mock(EmbeddedDnsServer.class);
    private final ContainerBuilder.Builder container = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
    private final Gen3AuthSidecar sidecar = new Gen3AuthSidecar(mock(ContainerBuilder.class),
            mock(ContainerLifecycleManager.class), mock(EmulatorConfig.class), JacksonConfig.jsonMapper(), networks,
            dns);

    @BeforeEach
    void networks() {
        when(networks.network(AmplifyGen3Service.SERVICE)).thenReturn(BACKENDS);
        when(networks.publishingNetwork(AmplifyGen3Service.SERVICE)).thenReturn(WAY_OUT);
        when(networks.flociAddressOn(BACKENDS)).thenReturn(Optional.of("172.30.0.2"));
        when(dns.getServerIp()).thenReturn(Optional.of("172.18.0.2"));
    }

    @Test
    void nativelyItIsOnTheNetworkOfTheDatabasesWithItsPortOnLoopback() {
        sidecar.customize(sidecar.place(container, PORT));

        verify(container).withNetworkMode(BACKENDS);
        verify(container).withLabels(BackendNetworks.memberLabels(AmplifyGen3Service.SERVICE));
        verify(container).withLoopbackPortBinding(PORT, 0);
        verify(container, never()).withJoinedNetwork(any());
        verify(container, never()).withResolverOnLocalAddress(any());
        onNoSharedNetwork();
    }

    @Test
    void withFlociOnTheInternalNetworkItHasAWayOutOfItsOwn() {
        when(networks.joinsBackendNetwork(Optional.empty())).thenReturn(true);
        when(networks.exposesOnlyToItsNetwork()).thenReturn(true);

        sidecar.customize(sidecar.place(container, PORT));

        verify(container).withNetworkMode(BACKENDS);
        verify(container).withJoinedNetwork(WAY_OUT);
        verify(container).withLabels(BackendNetworks.publisherLabels(AmplifyGen3Service.SERVICE));
        verify(container).withResolverOnLocalAddress("172.30.0.2");
        verify(container).withExposedPort(PORT);
        verify(container, never()).withLoopbackPortBinding(anyInt(), anyInt());
        onNoSharedNetwork();
    }

    @Test
    void withoutFlocisDnsServerItKeepsDockersResolver() {
        when(networks.joinsBackendNetwork(Optional.empty())).thenReturn(true);
        when(dns.getServerIp()).thenReturn(Optional.empty());

        sidecar.place(container, PORT);

        verify(container).withJoinedNetwork(WAY_OUT);
        verify(container, never()).withResolverOnLocalAddress(any());
    }

    @Test
    void aFlociWithoutAnAddressOnTheNetworkStartsNone() {
        when(networks.joinsBackendNetwork(Optional.empty())).thenReturn(true);
        when(networks.flociAddressOn(BACKENDS)).thenReturn(Optional.empty());

        assertThrows(IllegalStateException.class, () -> sidecar.place(container, PORT));
    }

    @Test
    void onHostNetworkingItsPortIsOnlyExposed() {
        when(networks.exposesOnlyToItsNetwork()).thenReturn(true);

        sidecar.place(container, PORT);

        verify(container).withLabels(BackendNetworks.memberLabels(AmplifyGen3Service.SERVICE));
        verify(container).withExposedPort(PORT);
        verify(container, never()).withJoinedNetwork(any());
        verify(container, never()).withLoopbackPortBinding(anyInt(), anyInt());
    }

    private void onNoSharedNetwork() {
        verify(container, never()).withDockerNetwork(any());
        verify(container, never()).withDynamicPort(anyInt());
        verify(container, never()).withPortBinding(anyInt(), anyInt());
    }
}
