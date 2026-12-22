package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Where the EKS Pod Identity server listens: only where the nodes' forwards reach Floci, whatever the API's host. */
class EksPodIdentityBindAddressesTest {

    private final EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final DockerBridgeAddress bridge = mock(DockerBridgeAddress.class);
    private final CurrentContainerNetworkResolver currentContainer = mock(CurrentContainerNetworkResolver.class);

    @BeforeEach
    void setUp() {
        when(config.services().eks().podIdentityHost()).thenReturn(Optional.empty());
        when(config.docker().hostOverride()).thenReturn(Optional.empty());
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
    }

    private EksPodIdentityBindAddresses addresses() {
        return new EksPodIdentityBindAddresses(config, detector, bridge, currentContainer, address -> true);
    }

    @Test
    void nativelyLoopbackAndTheBridgeAddress() {
        assertEquals(List.of("127.0.0.1", "172.17.0.1"), addresses().resolve());
        assertNull(addresses().membershipSource(), "natively there are no networks of Floci's own to follow");
    }

    /**
     * In a container, Floci's own address on each Docker network, followed as Floci joins networks: never the
     * wildcard the Docker images' API listens on, which other listeners take there.
     */
    @Test
    void inAContainerFlocisNetworkAddressesFollowedNeverAWildcard() {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(currentContainer.resolveListenerAddresses()).thenReturn(Map.of("floci-net", "172.20.0.5"));

        assertEquals(List.of("127.0.0.1", "172.17.0.1", "172.20.0.5"), addresses().resolve());
        assertSame(currentContainer, addresses().membershipSource());
    }

    @Test
    void aConfiguredHostOutsideLoopbackNeedsConsent() {
        when(config.services().eks().podIdentityHost()).thenReturn(Optional.of("10.0.0.7"));
        when(config.security().allowUnsafeNetworkExposure()).thenReturn(false);

        assertThrows(IllegalStateException.class, () -> addresses().resolve());
    }

    @Test
    void aConfiguredHostIsTheOneAddressAndFollowsNothing() {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(config.services().eks().podIdentityHost()).thenReturn(Optional.of("127.0.0.1"));

        assertEquals(List.of("127.0.0.1"), addresses().resolve());
        assertNull(addresses().membershipSource());
    }
}
