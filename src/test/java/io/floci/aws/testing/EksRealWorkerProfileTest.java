package io.floci.aws.testing;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class EksRealWorkerProfileTest {

    private static final List<String> PROPERTIES = List.of(
            EksRealWorkerProfile.BIND_ADDRESS_PROPERTY, EksRealWorkerProfile.HTTP_HOST_PROPERTY,
            EksRealWorkerProfile.HTTP_PORT_PROPERTY, EksRealWorkerProfile.CATALOG_PROPERTY,
            EksRealWorkerProfile.NETWORK_PROPERTY, EksRealWorkerProfile.NAMESPACE_PROPERTY,
            EksRealWorkerProfile.CONTROL_PLANE_IMAGE_PROPERTY, EksRealWorkerProfile.BOUNDED_PROPERTY,
            EksRealWorkerProfile.GUEST_VM_KVM_PROPERTY, EksRealWorkerProfile.GUEST_VM_KVM_GROUP_PROPERTY);

    @TempDir
    Path directory;

    private String address;

    @BeforeEach
    void harness() throws IOException {
        Optional<String> assigned = assignedPrivateAddress();
        assumeTrue(assigned.isPresent(), "needs an assigned private IPv4 interface address");
        address = assigned.get();
        Path catalog = Files.writeString(directory.resolve("catalog.yaml"), "images: []\n");
        System.setProperty(EksRealWorkerProfile.BIND_ADDRESS_PROPERTY, address);
        System.setProperty(EksRealWorkerProfile.HTTP_PORT_PROPERTY, "4566");
        System.setProperty(EksRealWorkerProfile.CATALOG_PROPERTY, catalog.toString());
        System.setProperty(EksRealWorkerProfile.NETWORK_PROPERTY, "recovery-eks-worker-net");
        System.setProperty(EksRealWorkerProfile.NAMESPACE_PROPERTY, "recovery-eks-worker-check");
        System.setProperty(EksRealWorkerProfile.CONTROL_PLANE_IMAGE_PROPERTY,
                "rancher/k3s@sha256:" + "0".repeat(64));
    }

    @AfterEach
    void clear() {
        PROPERTIES.forEach(System::clearProperty);
    }

    @Test
    void unsetTheListenerIsThePrivateAddress() {
        Map<String, String> overrides = new EksRealWorkerProfile().getConfigOverrides();

        assertEquals(address, overrides.get("quarkus.http.host"));
        assertEquals(address, overrides.get("quarkus.http.test-host"));
        assertAdvertisesThePrivateAddress(overrides);
    }

    @Test
    void thePrivateAddressAsTheListenerChangesNothing() {
        Map<String, String> unset = new EksRealWorkerProfile().getConfigOverrides();
        System.setProperty(EksRealWorkerProfile.HTTP_HOST_PROPERTY, address);

        assertEquals(unset, new EksRealWorkerProfile().getConfigOverrides());
    }

    @Test
    void aKvmLaneListensOnEveryInterfaceAndStillAdvertisesThePrivateAddress() {
        System.setProperty(EksRealWorkerProfile.GUEST_VM_KVM_PROPERTY, "true");
        System.setProperty(EksRealWorkerProfile.HTTP_HOST_PROPERTY, "0.0.0.0");

        Map<String, String> overrides = new EksRealWorkerProfile().getConfigOverrides();

        assertEquals("0.0.0.0", overrides.get("quarkus.http.host"));
        assertEquals("0.0.0.0", overrides.get("quarkus.http.test-host"));
        assertAdvertisesThePrivateAddress(overrides);
        assertEquals(Set.of("quarkus.http.host", "quarkus.http.test-host"), overrides.entrySet().stream()
                .filter(entry -> entry.getValue().contains("0.0.0.0")).map(Map.Entry::getKey)
                .collect(Collectors.toSet()), "only the listener names 0.0.0.0");
    }

    @Test
    void everyInterfaceOutsideAKvmLaneIsRefused() {
        System.setProperty(EksRealWorkerProfile.HTTP_HOST_PROPERTY, "0.0.0.0");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new EksRealWorkerProfile().getConfigOverrides());
        assertTrue(refused.getMessage().contains(EksRealWorkerProfile.GUEST_VM_KVM_PROPERTY), refused.getMessage());

        System.setProperty(EksRealWorkerProfile.GUEST_VM_KVM_PROPERTY, "false");
        assertThrows(IllegalArgumentException.class, () -> new EksRealWorkerProfile().getConfigOverrides());
    }

    @ParameterizedTest
    @ValueSource(strings = {"::", "[::]", "0.0.0.0 ", "localhost", "127.0.0.1", "192.0.2.10", "10.0.0.0/8", ""})
    void anyOtherListenerIsRefusedEvenInAKvmLane(String host) {
        System.setProperty(EksRealWorkerProfile.GUEST_VM_KVM_PROPERTY, "true");
        System.setProperty(EksRealWorkerProfile.HTTP_HOST_PROPERTY, host);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new EksRealWorkerProfile().getConfigOverrides());
        assertTrue(refused.getMessage().contains("listener"), refused.getMessage());
    }

    private void assertAdvertisesThePrivateAddress(Map<String, String> overrides) {
        assertEquals("http://" + address + ":4566", overrides.get("floci.base-url"));
        assertEquals(address, overrides.get("floci.docker.host-override"));
    }

    private static Optional<String> assignedPrivateAddress() throws IOException {
        for (NetworkInterface nic : NetworkInterface.networkInterfaces().toList()) {
            for (InetAddress candidate : nic.inetAddresses().toList()) {
                if (candidate instanceof Inet4Address && candidate.isSiteLocalAddress()) {
                    return Optional.of(candidate.getHostAddress());
                }
            }
        }
        return Optional.empty();
    }
}
