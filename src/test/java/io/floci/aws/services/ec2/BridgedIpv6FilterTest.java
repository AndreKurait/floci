package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.net.VpcIpv6Blocks;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Whether the host filters the IPv6 of a VPC's network, and the one warning about it. */
class BridgedIpv6FilterTest {

    private static final String VPC = "floci-vpc-1";
    private static final String BRIDGE = "br-0123456789ab";
    private static final String OTHER_VPC = "floci-vpc-2";
    private static final String OTHER_BRIDGE = "br-ba9876543210";

    @TempDir Path host;
    private final DockerClient docker = mock(DockerClient.class);
    private BridgedIpv6Filter filter;

    @BeforeEach
    void aHostWithTwoVpcNetworks() throws IOException {
        InspectNetworkCmd inspect = mock(InspectNetworkCmd.class);
        when(docker.inspectNetworkCmd()).thenReturn(inspect);
        when(inspect.withNetworkId(anyString())).thenThrow(new NotFoundException("no such network"));
        network(inspect, VPC, "0123456789abcdef");
        network(inspect, OTHER_VPC, "ba9876543210fedc");
        interfaces(BRIDGE, OTHER_BRIDGE);
        filter = new BridgedIpv6Filter(docker, host);
    }

    @Test
    void theSettingForAllBridgesFiltersOnceTheModuleIsLoaded() throws IOException {
        assertEquals(Optional.empty(), filter.filteredBridge(VPC), "no module");
        everyBridge("1");
        assertEquals(Optional.of(BRIDGE), filter.filteredBridge(VPC));
        assertEquals(Optional.of(OTHER_BRIDGE), filter.filteredBridge(OTHER_VPC));
        everyBridge("0");
        ownBridge(BRIDGE, "0");
        assertEquals(Optional.empty(), filter.filteredBridge(VPC), "turned off");
    }

    @Test
    void aBridgesOwnSettingFiltersThatBridgeAlone() throws IOException {
        ownBridge(BRIDGE, "1");
        ownBridge(OTHER_BRIDGE, "0");
        assertEquals(Optional.empty(), filter.filteredBridge(VPC), "nothing reads it without the module");
        everyBridge("0");
        assertEquals(Optional.of(BRIDGE), filter.filteredBridge(VPC));
        assertEquals(Optional.empty(), filter.filteredBridge(OTHER_VPC));
    }

    /** Floci in a container with a network of its own has the setting of its own namespace, on by default. */
    @Test
    void theSettingOfANamespaceWithoutTheBridgeTellsNothing() throws IOException {
        everyBridge("1");
        ownBridge(BRIDGE, "1");
        interfaces("eth0", BRIDGE + "c", OTHER_BRIDGE);
        assertEquals(Optional.empty(), filter.filteredBridge(VPC));
        assertEquals(List.of(), warnings(() -> filter.warnOnce(VPC)));
    }

    @Test
    void whatCannotBeReadTellsNothing() throws IOException {
        everyBridge("1");
        assertEquals(Optional.empty(), filter.filteredBridge("gone"), "Docker does not have the network");
        Files.delete(host.resolve("proc/net/dev"));
        assertEquals(Optional.empty(), filter.filteredBridge(VPC), "no list of interfaces");
        interfaces(BRIDGE);
        everyBridge("0");
        assertEquals(Optional.empty(), filter.filteredBridge(VPC), "no setting of the bridge");
        assertEquals(List.of(), warnings(() -> filter.warnOnce(VPC)));
    }

    /** The module may be loaded only after the first guest has started, so each later guest and node asks again. */
    @Test
    void theRouterWarnsOnceWhenAGuestOrANodeFindsTheHostFiltering() throws IOException {
        VpcNetworkManager networks = mock(VpcNetworkManager.class);
        when(networks.ipv6RouterAddress(anyString(), anyString())).thenReturn(Optional.empty());
        assertEquals(List.of(), warnings(() -> guest(router(networks), VPC)));

        everyBridge("1");
        Ec2Ipv6VpcRouter router = router(networks);
        List<String> atAGuest = warnings(() -> {
            guest(router, VPC);
            guest(router, OTHER_VPC);
            node(router, OTHER_VPC);
        });
        assertEquals(1, atAGuest.size(), atAGuest.toString());
        assertTrue(atAGuest.getFirst().contains("end the filtering on every bridge, also of its other networks, with"
                + " \"sysctl net.bridge.bridge-nf-call-ip6tables=0\""), atAGuest.getFirst());
        assertTrue(atAGuest.getFirst().contains("For IPv6 between instances alone it is enough to accept it on the"
                + " bridge of each VPC network, here with \"ip6tables -I DOCKER-USER -i " + BRIDGE + " -o " + BRIDGE
                + " -j ACCEPT\""), atAGuest.getFirst());

        filter = new BridgedIpv6Filter(docker, host);
        List<String> atANode = warnings(() -> node(router(networks), OTHER_VPC));
        assertEquals(1, atANode.size(), atANode.toString());
        assertTrue(atANode.getFirst().contains("-i " + OTHER_BRIDGE + " -o " + OTHER_BRIDGE), atANode.getFirst());
    }

    @Test
    void oneRuleIsNamedForAllBridgesThatFlociNamed() throws IOException {
        Network network = docker.inspectNetworkCmd().withNetworkId(VPC).exec();
        when(network.getOptions()).thenReturn(Map.of("com.docker.network.bridge.name", "br-floci0a1b2c3"));
        interfaces("br-floci0a1b2c3");
        everyBridge("1");
        assertEquals(Optional.of("br-floci0a1b2c3"), filter.filteredBridge(VPC));
        List<String> warnings = warnings(() -> filter.warnOnce(VPC));
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("\"ip6tables -I DOCKER-USER -i br-floci+ -o br-floci+ -j ACCEPT\""),
                warnings.getFirst());
    }

    private Ec2Ipv6VpcRouter router(VpcNetworkManager networks) {
        return new Ec2Ipv6VpcRouter(docker, mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                mock(EmulatorConfig.class), networks, () -> VpcIpv6Blocks.of(List.of()), filter);
    }

    /** Without a subnet nothing is started for the guest. */
    private static void guest(Ec2Ipv6VpcRouter router, String network) {
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> router.join("us-east-1", "subnet-1", network, "2600:1f18:abcd:ef00::/56"));
        assertEquals("No IPv6 router address for subnet subnet-1", refused.getMessage());
    }

    private static void node(Ec2Ipv6VpcRouter router, String network) {
        assertFalse(router.serve("us-east-1", "subnet-1", network, "node", "10.1.2.10", "fd5a::10"),
                "no node runs here");
    }

    private static List<String> warnings(Runnable action) {
        return LogCapture.formattedFromThisThread(BridgedIpv6Filter.class, action).stream()
                .filter(line -> line.startsWith("IPv6 between EC2 instances")).toList();
    }

    private static void network(InspectNetworkCmd inspect, String name, String id) {
        InspectNetworkCmd named = mock(InspectNetworkCmd.class);
        Network network = mock(Network.class);
        when(network.getId()).thenReturn(id);
        when(named.exec()).thenReturn(network);
        doReturn(named).when(inspect).withNetworkId(name);
    }

    private void interfaces(String... names) throws IOException {
        StringBuilder list = new StringBuilder("""
                Inter-|   Receive                                                |  Transmit
                 face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop
                """);
        for (String name : names) {
            list.append("  ").append(name).append(": 1296 16 0 0 0 0 0 0 1296 16 0 0\n");
        }
        write("proc/net/dev", list.toString());
    }

    private void everyBridge(String value) throws IOException {
        write("proc/sys/net/bridge/bridge-nf-call-ip6tables", value + "\n");
    }

    private void ownBridge(String bridge, String value) throws IOException {
        write("sys/class/net/" + bridge + "/bridge/nf_call_ip6tables", value + "\n");
    }

    private void write(String file, String text) throws IOException {
        Files.createDirectories(host.resolve(file).getParent());
        Files.writeString(host.resolve(file), text);
    }
}
