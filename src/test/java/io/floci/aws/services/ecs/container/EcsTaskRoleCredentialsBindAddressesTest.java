package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EcsTaskRoleCredentialsBindAddressesTest {

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final DockerBridgeAddress bridge = mock(DockerBridgeAddress.class);

    private String apiHost = "127.0.0.1";

    // On a host whose interfaces hold hostAddresses, with the API on apiHost.
    private EcsTaskRoleCredentialsBindAddresses addresses(Set<String> hostAddresses) {
        return new EcsTaskRoleCredentialsBindAddresses(config, () -> apiHost, detector,
                new HostListenerAddresses(config, () -> apiHost, detector, bridge, hostAddresses::contains));
    }

    private EcsTaskRoleCredentialsBindAddresses addresses() {
        return addresses(Set.of());
    }

    private void runningNatively() {
        when(detector.isRunningInContainer()).thenReturn(false);
    }

    @Test
    void nativelyByDefaultItListensOnLoopbackAndTheDockerBridgeOnly() {
        runningNatively();
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));

        List<String> resolved = addresses().resolve();

        assertEquals(List.of("127.0.0.1", "172.17.0.1"), resolved);
        assertFalse(resolved.contains("0.0.0.0"), resolved::toString);
    }

    @Test
    void nativelyWithoutADockerBridgeItListensOnLoopbackAlone() {
        // Docker Desktop: host.docker.internal reaches the host's loopback, and there is no docker0.
        runningNatively();
        when(bridge.resolve()).thenReturn(Optional.empty());

        assertEquals(List.of("127.0.0.1"), addresses().resolve());
    }

    @Test
    void nativelyNeitherConsentNorAWildcardApiWidensIt() {
        runningNatively();
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);
        apiHost = "0.0.0.0";

        assertEquals(List.of("127.0.0.1", "172.17.0.1"), addresses().resolve());
    }

    @Test
    void inAContainerWhoseApiListensEverywhereItStillListensOnEveryAddress() {
        when(detector.isRunningInContainer()).thenReturn(true);
        apiHost = "0.0.0.0";

        assertEquals(List.of("0.0.0.0"), addresses().resolve());
        verifyNoInteractions(bridge);
    }

    /**
     * A {@code container} environment variable, a Flatpak terminal or host networking makes Floci seem to run in a
     * container; with its API on loopback it listens where it would natively.
     */
    @Test
    void seemingToRunInAContainerWithALoopbackApiIsNotEnoughToListenEverywhere() {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));

        assertEquals(List.of("127.0.0.1", "172.17.0.1"), addresses().resolve());
    }

    @Test
    void nativelyItAddsAHostOverrideOnLoopback() {
        runningNatively();
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        when(config.docker().hostOverride()).thenReturn(Optional.of(" 127.0.0.2 "));

        assertEquals(List.of("127.0.0.1", "172.17.0.1", "127.0.0.2"), addresses().resolve());
    }

    @Test
    void nativelyAHostOverrideAlreadyListenedOnIsNotRepeated() {
        runningNatively();
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        when(config.docker().hostOverride()).thenReturn(Optional.of("172.17.0.1"));

        assertEquals(List.of("127.0.0.1", "172.17.0.1"), addresses().resolve());
    }

    @Test
    void nativelyAHostOverrideOutsideLoopbackNeedsConsent() {
        runningNatively();
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(config.docker().hostOverride()).thenReturn(Optional.of("192.0.2.10"));

        assertEquals(List.of("127.0.0.1"), addresses(Set.of("192.0.2.10")).resolve());

        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);
        assertEquals(List.of("127.0.0.1", "192.0.2.10"), addresses(Set.of("192.0.2.10")).resolve());
    }

    @ParameterizedTest
    @ValueSource(strings = {"192.0.2.10", "floci.example", "0.0.0.0", "::"})
    void nativelyAHostOverrideThatIsNotAnAddressOfThisHostIsLeftOut(String override) {
        runningNatively();
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);
        when(config.docker().hostOverride()).thenReturn(Optional.of(override));

        assertEquals(List.of("127.0.0.1"), addresses(Set.of("0.0.0.0", "::")).resolve());
    }

    @Test
    void anExplicitHostOnLoopbackIsTheOneAddress() {
        runningNatively();
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        when(config.services().ecs().taskRoleCredentials().host()).thenReturn(Optional.of("[::1]"));

        assertEquals(List.of("::1"), addresses().resolve());
    }

    @Test
    void anExplicitHostWinsInAContainerToo() {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(config.services().ecs().taskRoleCredentials().host()).thenReturn(Optional.of("127.0.0.1"));

        assertEquals(List.of("127.0.0.1"), addresses().resolve());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "::", "192.0.2.10"})
    void anExplicitHostOutsideLoopbackNeedsConsent(String host) {
        runningNatively();
        when(config.services().ecs().taskRoleCredentials().host()).thenReturn(Optional.of(host));

        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> addresses().resolve());
        assertTrue(refused.getMessage().contains("FLOCI_SERVICES_ECS_TASK_ROLE_CREDENTIALS_HOST"),
                refused.getMessage());

        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);
        assertEquals(List.of(host), addresses().resolve());
    }

    @Test
    void aBlankExplicitHostCountsAsUnset() {
        runningNatively();
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(config.services().ecs().taskRoleCredentials().host()).thenReturn(Optional.of("  "));

        assertEquals(List.of("127.0.0.1"), addresses().resolve());
    }

    @Test
    void inAContainerWhoseNetworksCannotBeReadTheRefusalCarriesTheOtherAddresses() {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(config.docker().hostOverride()).thenReturn(Optional.of("127.0.0.2"));
        EcsTaskRoleCredentialsBindAddresses addresses = new EcsTaskRoleCredentialsBindAddresses(config, () -> apiHost,
                detector, new HostListenerAddresses(config, () -> apiHost, detector, bridge, address -> true, () -> {
                    throw new IllegalStateException("Docker cannot inspect this container");
                }));

        HostListenerAddresses.NetworksUnreadable unreadable = assertThrows(
                HostListenerAddresses.NetworksUnreadable.class, addresses::resolve);

        assertEquals(List.of("127.0.0.1", "127.0.0.2"), unreadable.addresses());
        assertEquals("Docker cannot inspect this container", unreadable.getMessage());
    }
}
