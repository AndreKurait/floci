package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NativeVpcAddressSpaceTest {
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String OWNER = "isolation-test/4566";
    private static final EmulatorConfig CONFIG = config();

    private static EmulatorConfig config() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("isolation-test"));
        when(config.port()).thenReturn(4566);
        return config;
    }

    @ParameterizedTest
    @ValueSource(strings = {"io.floci.owner", "io.floci.account", "io.floci.region"})
    void rejectsHelpersOutsideTheOwningScope(String label) {
        Map<String, String> labels = labels();
        labels.put(label, "different");
        assertThrows(IllegalStateException.class, () ->
                NativeVpcAddressSpace.guardTable(helper(labels), CONFIG, ACCOUNT, REGION));
    }

    @Test
    void acceptsOnlyTheWorkloadAndNatNamespaceGuards() {
        assertEquals("floci_sg", NativeVpcAddressSpace.guardTable(helper(labels()), CONFIG, ACCOUNT, REGION));
        Map<String, String> labels = labels();
        labels.remove(ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL);
        assertThrows(IllegalStateException.class, () ->
                NativeVpcAddressSpace.guardTable(helper(labels), CONFIG, ACCOUNT, REGION));
        labels.put(ContainerStorageHelper.SERVICE_LABEL, "vpc-nat");
        assertEquals("floci_public_nat",
                NativeVpcAddressSpace.guardTable(helper(labels), CONFIG, ACCOUNT, REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"host", "container:other"})
    void refusesToChangeAnotherNetworkNamespace(String mode) {
        InspectContainerResponse helper = helper(labels());
        helper.getHostConfig().withNetworkMode(mode);
        assertThrows(IllegalStateException.class, () ->
                NativeVpcAddressSpace.guardTable(helper, CONFIG, ACCOUNT, REGION));
    }

    @Test
    void detectsControlTransportOverlapFromItsWholeSubnet() {
        ContainerNetwork transport = JSON.convertValue(
                Map.of("IPAddress", "172.18.0.2", "IPPrefixLen", 16), ContainerNetwork.class);
        NativeVpcAddressSpace.rejectTransportOverlap(cidr("10.0.0.0/16"), transport);
        assertThrows(IllegalStateException.class, () ->
                NativeVpcAddressSpace.rejectTransportOverlap(cidr("172.18.3.0/24"), transport));
    }

    @Test
    void selectsTheAttachedInterfaceByMacInsteadOfInterfaceOrder() throws Exception {
        assertEquals("eth2", NativeVpcAddressSpace.deviceFor(JSON.readTree("""
                [{"ifname":"eth0","address":"02:00:00:00:00:01"},
                 {"ifname":"eth2","address":"02:00:00:00:00:02"}]
                """), "02:00:00:00:00:02"));
        assertThrows(IllegalStateException.class, () ->
                NativeVpcAddressSpace.deviceFor(JSON.readTree("[]"), "02:00:00:00:00:02"));
        assertThrows(IllegalStateException.class, () ->
                NativeVpcAddressSpace.deviceFor(JSON.readTree("""
                        [{"ifname":"eth1","address":"02:00:00:00:00:02"},
                         {"ifname":"eth2","address":"02:00:00:00:00:02"}]
                        """), "02:00:00:00:00:02"));
    }

    @Test
    void theInterfacesExchangeTheirNamesOnlyWhileTheyAreDown() {
        List<String> links = NativeVpcAddressSpace.firstDeviceCommands("eth1").lines()
                .filter(line -> line.startsWith("ip link")).toList();
        assertEquals(List.of("ip link set dev eth0 down", "ip link set dev eth1 down",
                "ip link set dev eth0 name floci-control", "ip link set dev eth1 name eth0",
                "ip link set dev floci-control name eth1", "ip link set dev eth1 up", "ip link set dev eth0 up"),
                links);
        assertThrows(IllegalArgumentException.class, () -> NativeVpcAddressSpace.firstDeviceCommands("eth1; true"));
    }

    @Test
    void nativeAddressVerificationRequiresTheDeclaredNetworkAndItsTransportIdentity() {
        Map<String, Object> attachment = new HashMap<>(Map.of("MacAddress", "02:00:00:00:00:02",
                "NetworkID", "native-network-id", "IPAddress", "172.28.0.2"));
        InspectContainerResponse helper = JSON.convertValue(Map.of("NetworkSettings",
                Map.of("Networks", Map.of("native-network", attachment))), InspectContainerResponse.class);
        assertEquals("02:00:00:00:00:02",
                NativeVpcAddressSpace.nativeAttachment(helper, "native-network").getMacAddress());
        assertThrows(IllegalStateException.class, () ->
                NativeVpcAddressSpace.nativeAttachment(helper, "another-network"));
        assertThrows(IllegalStateException.class, () ->
                NativeVpcAddressSpace.nativeAttachment(helper(labels()), "native-network"));
        attachment.put("IPAddress", "");
        InspectContainerResponse withoutTransport = JSON.convertValue(Map.of("NetworkSettings",
                Map.of("Networks", Map.of("native-network", attachment))), InspectContainerResponse.class);
        assertThrows(IllegalStateException.class, () ->
                NativeVpcAddressSpace.nativeAttachment(withoutTransport, "native-network"));
    }

    @Test
    void refusesInvalidOrOutOfScopeAddressCommands() {
        assertThrows(IllegalArgumentException.class, () -> NativeVpcAddressSpace.commands(
                "eth1; true", "10.0.1.10", cidr("10.0.1.0/24"), cidr("10.0.0.0/16")));
        assertThrows(IllegalArgumentException.class, () -> NativeVpcAddressSpace.commands(
                "eth1", "10.0.2.10", cidr("10.0.1.0/24"), cidr("10.0.0.0/16")));
        assertThrows(IllegalArgumentException.class, () -> NativeVpcAddressSpace.commands(
                "eth1", "10.1.1.10", cidr("10.1.1.0/24"), cidr("10.0.0.0/16")));
    }

    @Test
    void verifiesTheNativeSubnetMaskAndAbsenceOfTransportAddressesAndIpv6() throws Exception {
        NativeVpcAddressSpace.verifyAddress(JSON.readTree("""
                [{"addr_info":[{"family":"inet","local":"10.0.1.10","prefixlen":24}]}]
                """), "10.0.1.10", 24);
        assertThrows(IllegalStateException.class, () -> NativeVpcAddressSpace.verifyAddress(JSON.readTree("""
                [{"addr_info":[{"family":"inet","local":"10.0.1.10","prefixlen":16}]}]
                """), "10.0.1.10", 24));
        assertThrows(IllegalStateException.class, () -> NativeVpcAddressSpace.verifyAddress(JSON.readTree("""
                [{"addr_info":[{"family":"inet","local":"10.0.1.10","prefixlen":24},
                               {"family":"inet6","local":"fd00::2","prefixlen":64}]}]
                """), "10.0.1.10", 24));
        assertThrows(IllegalStateException.class, () -> NativeVpcAddressSpace.verifyAddress(JSON.readTree("""
                [{"addr_info":[{"family":"inet","local":"10.0.1.10","prefixlen":24},
                               {"family":"inet","local":"172.28.0.2","prefixlen":16}]}]
                """), "10.0.1.10", 24));
    }

    @Test
    void aDualStackGuestsNativeInterfaceKeepsOnlyItsOwnIpv6Address() throws Exception {
        String ipv4Only = NativeVpcAddressSpace.commands("eth1", "10.0.1.10", cidr("10.0.1.0/24"),
                cidr("10.0.0.0/16"));
        String dualStack = NativeVpcAddressSpace.commands("eth1", "10.0.1.10", cidr("10.0.1.0/24"),
                cidr("10.0.0.0/16"), true);
        assertEquals(ipv4Only, NativeVpcAddressSpace.commands("eth1", "10.0.1.10", cidr("10.0.1.0/24"),
                cidr("10.0.0.0/16"), false));
        assertEquals(4, ipv4Only.lines().filter(line -> line.endsWith("meta nfproto ipv6 drop")).count());
        assertFalse(dualStack.contains("nfproto ipv6"), dualStack);
        assertEquals(ipv4Only.lines().filter(line -> !line.endsWith("meta nfproto ipv6 drop")).toList(),
                dualStack.lines().toList(), "only the IPv6 drop rules differ");

        String own = """
                [{"addr_info":[{"family":"inet","local":"10.0.1.10","prefixlen":24},
                               {"family":"inet6","local":"2600:1f18:abcd:ef01::1234","prefixlen":64}]}]
                """;
        NativeVpcAddressSpace.verifyAddress(JSON.readTree(own), "10.0.1.10", 24,
                "2600:1f18:abcd:ef01:0:0:0:1234");
        assertThrows(IllegalStateException.class,
                () -> NativeVpcAddressSpace.verifyAddress(JSON.readTree(own), "10.0.1.10", 24));
        assertThrows(IllegalStateException.class, () -> NativeVpcAddressSpace.verifyAddress(JSON.readTree(own),
                "10.0.1.10", 24, "2600:1f18:abcd:ef01::99"));
        assertThrows(IllegalStateException.class, () -> NativeVpcAddressSpace.verifyAddress(JSON.readTree("""
                [{"addr_info":[{"family":"inet","local":"10.0.1.10","prefixlen":24},
                               {"family":"inet6","local":"2600:1f18:abcd:ef01::1234","prefixlen":64},
                               {"family":"inet6","local":"fe80::1","prefixlen":64}]}]
                """), "10.0.1.10", 24, "2600:1f18:abcd:ef01::1234"));
    }

    private static Cidr4 cidr(String text) {
        return Cidr4.parse(text).orElseThrow();
    }

    private static Map<String, String> labels() {
        return new HashMap<>(Map.of(ContainerStorageHelper.OWNER_LABEL, OWNER,
                ContainerStorageHelper.ACCOUNT_LABEL, ACCOUNT, ContainerStorageHelper.REGION_LABEL, REGION,
                ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true"));
    }

    private static InspectContainerResponse helper(Map<String, String> labels) {
        return JSON.convertValue(Map.of("Config", Map.of("Labels", labels),
                "HostConfig", Map.of("NetworkMode", "bridge")), InspectContainerResponse.class);
    }
}
