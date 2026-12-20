package io.floci.aws.services.elbv2;

import com.github.dockerjava.api.model.Network;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.DockerHostResolver;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ElbV2PrivateListenerHostTest {

    private final DockerHostResolver resolver = mock(DockerHostResolver.class);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class, RETURNS_DEEP_STUBS);

    @Test
    void aNamedControlNetworkUsesFlocisOwnAddressWithoutInspectingTheHostBridge() {
        when(resolver.attachedAddressOn("control")).thenReturn(Optional.of("172.20.0.8"));

        assertEquals("172.20.0.8", ElbV2LoadBalancerAddresses.listenerHost(resolver, "control", lifecycle));
        verifyNoInteractions(lifecycle);
    }

    @Test
    void theDefaultContainerNetworkUsesFlocisOwnContainerAddress() {
        when(resolver.resolveContainerIp()).thenReturn(Optional.of("172.21.0.8"));

        assertEquals("172.21.0.8", ElbV2LoadBalancerAddresses.listenerHost(resolver, null, lifecycle));
        verifyNoInteractions(lifecycle);
    }

    @Test
    void aNativeLinuxHostUsesOnlyTheInspectedDockerBridgeGateway() {
        when(resolver.isLinuxHost()).thenReturn(true);
        Network bridge = mock(Network.class, RETURNS_DEEP_STUBS);
        Network.Ipam.Config ipam = mock(Network.Ipam.Config.class);
        when(ipam.getGateway()).thenReturn("240.10.0.1");
        when(bridge.getIpam().getConfig()).thenReturn(List.of(ipam));
        when(lifecycle.getDockerClient().inspectNetworkCmd().withNetworkId("bridge").exec()).thenReturn(bridge);

        assertEquals("240.10.0.1", ElbV2LoadBalancerAddresses.listenerHost(resolver, null, lifecycle));
    }

    @Test
    void aHostWithoutABridgeGatewayDoesNotFallBackToAWildcard() {
        when(resolver.isLinuxHost()).thenReturn(true);

        assertThrows(IllegalStateException.class,
                () -> ElbV2LoadBalancerAddresses.listenerHost(resolver, null, lifecycle));
    }

    @Test
    void aDesktopHostUsesLoopbackForItsHostGatewayProxy() {
        assertEquals("127.0.0.1", ElbV2LoadBalancerAddresses.listenerHost(resolver, null, lifecycle));
        verifyNoInteractions(lifecycle);
    }

    @Test
    void anUnspecifiedControlAddressIsRefused() {
        when(resolver.attachedAddressOn("control")).thenReturn(Optional.of("0.0.0.0"));

        assertThrows(IllegalStateException.class,
                () -> ElbV2LoadBalancerAddresses.listenerHost(resolver, "control", lifecycle));
        verifyNoInteractions(lifecycle);
    }
}
