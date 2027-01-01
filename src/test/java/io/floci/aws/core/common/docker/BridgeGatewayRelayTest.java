package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.docker.ContainerDetector;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// The relay listens on a port this class picks and releases first.
@ResourceLock(ParallelLocks.PORTS)
class BridgeGatewayRelayTest {

    /**
     * A gateway it is told of, as the EC2 control network's, is listened on as well, exactly that address, before and
     * after the relay starts on the default bridge, and told twice it opens once.
     */
    @Test
    void itAlsoListensOnExactlyEachGatewayItIsToldOf() throws Exception {
        int port = FreePorts.anyInterfacePort();
        Vertx vertx = Vertx.vertx();
        BridgeGatewayRelay relay = relay(vertx, "127.0.0.1", port);
        try {
            relay.relayOn("127.0.2.2", List.of()).get(5, TimeUnit.SECONDS);
            assertTrue(connects("127.0.2.2", port), "open once its future completes, with no start on the bridge");
            relay.start();
            CompletableFuture<Void> opening = relay.relayOn("127.0.2.3", List.of());
            assertSame(opening, relay.relayOn("127.0.2.3", List.of()));
            opening.get(5, TimeUnit.SECONDS);

            for (String gateway : List.of("127.0.2.1", "127.0.2.2", "127.0.2.3")) {
                await().atMost(Duration.ofSeconds(5)).until(() -> connects(gateway, port));
            }
            assertFalse(connects("127.0.2.4", port));
        } finally {
            relay.onStop(null);
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /** A gateway whose port another process holds is told to the caller, and tried again when next asked for. */
    @Test
    void aGatewayItCannotListenOnFailsAndIsTriedAgain() throws Exception {
        int port = FreePorts.anyInterfacePort();
        Vertx vertx = Vertx.vertx();
        BridgeGatewayRelay relay = relay(vertx, "127.0.0.1", port);
        try {
            try (ServerSocket held = new ServerSocket(port, 1, InetAddress.getByName("127.0.2.2"))) {
                CompletableFuture<Void> refused = relay.relayOn("127.0.2.2", List.of());
                ExecutionException failure = assertThrows(ExecutionException.class,
                        () -> refused.get(5, TimeUnit.SECONDS));
                assertThat(failure.getCause(), instanceOf(BindException.class));
                assertThat(held.getLocalPort(), equalTo(port));
            }

            relay.relayOn("127.0.2.2", List.of()).get(5, TimeUnit.SECONDS);

            assertTrue(connects("127.0.2.2", port));
        } finally {
            relay.onStop(null);
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /** An API on every address answers on the gateway itself, so the relay opens nothing there and refuses nothing. */
    @Test
    void withAnApiOnEveryAddressAGatewayNeedsNoListener() throws Exception {
        int port = FreePorts.anyInterfacePort();
        Vertx vertx = Vertx.vertx();
        BridgeGatewayRelay relay = relay(vertx, "0.0.0.0", port);
        try {
            relay.relayOn("127.0.2.2", List.of()).get(5, TimeUnit.SECONDS);

            assertFalse(connects("127.0.2.2", port));
        } finally {
            relay.onStop(null);
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * An API on one address outside loopback answers neither on the gateway nor through this relay, so whoever needs
     * the gateway is told, with the setting that puts the API there.
     */
    @Test
    void withAnApiOnOneOtherAddressAGatewayIsRefused() throws Exception {
        int port = FreePorts.anyInterfacePort();
        Vertx vertx = Vertx.vertx();
        BridgeGatewayRelay relay = relay(vertx, "192.0.2.10", port);
        try {
            ExecutionException refused = assertThrows(ExecutionException.class,
                    () -> relay.relayOn("127.0.2.2", List.of()).get(5, TimeUnit.SECONDS));

            assertThat(refused.getCause().getMessage(),
                    containsString("QUARKUS_HTTP_HOST) puts the API on 192.0.2.10"));
            assertFalse(connects("127.0.2.2", port));
        } finally {
            relay.onStop(null);
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * Its containers' first connections are relayed with no read of Docker's networks, which a burst of them would
     * outrun: the relay reads at most once in five seconds.
     */
    @Test
    void theSubnetsOfAGatewaysNetworkAreAdmittedWithoutReadingDocker() throws Exception {
        int port = FreePorts.anyInterfacePort();
        Vertx vertx = Vertx.vertx();
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        BridgeGatewayRelay relay = relay(vertx, "127.0.0.1", port, docker);
        clearInvocations(docker);
        vertx.createNetServer().connectHandler(socket -> socket.end(Buffer.buffer("floci")))
                .listen(port, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        try {
            relay.relayOn("127.0.2.2", List.of("127.0.3.0/24")).get(5, TimeUnit.SECONDS);

            assertThat(read("127.0.3.7", "127.0.2.2", port), equalTo("floci"));
            verify(docker, never()).listNetworksCmd();
            assertThat(read("127.0.4.7", "127.0.2.2", port), equalTo(""));
            verify(docker).listNetworksCmd();
        } finally {
            relay.onStop(null);
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /** Once its network is gone the gateway may be another network's, whose containers Floci does not serve there. */
    @Test
    void aGatewayItLeavesIsClosedAndCanBeRelayedOnAgain() throws Exception {
        int port = FreePorts.anyInterfacePort();
        Vertx vertx = Vertx.vertx();
        BridgeGatewayRelay relay = relay(vertx, "127.0.0.1", port);
        try {
            relay.relayOn("127.0.2.2", List.of()).get(5, TimeUnit.SECONDS);
            relay.relayOn("127.0.2.3", List.of()).get(5, TimeUnit.SECONDS);

            relay.leave("127.0.2.2");
            relay.leave("127.0.2.4");

            await().atMost(Duration.ofSeconds(5)).until(() -> !connects("127.0.2.2", port));
            assertTrue(connects("127.0.2.3", port));
            await().atMost(Duration.ofSeconds(5)).ignoreException(ExecutionException.class).until(() -> {
                relay.relayOn("127.0.2.2", List.of()).get(5, TimeUnit.SECONDS);
                return connects("127.0.2.2", port);
            });
        } finally {
            relay.onStop(null);
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * Whoever asked for a gateway reports why it could not be had. The relay's own advice, to put the API on another
     * address, is for the default bridge alone: here it would widen the API and leave the gateway without it.
     */
    @Test
    void onlyTheDefaultBridgesGatewayIsWarnedOfWithAdviceToWidenTheApi() throws Exception {
        int port = FreePorts.anyInterfacePort();
        Vertx vertx = Vertx.vertx();
        BridgeGatewayRelay relay = relay(vertx, "127.0.0.1", port);
        try (ServerSocket onBridge = new ServerSocket(port, 1, InetAddress.getByName("127.0.2.1"));
             ServerSocket onGateway = new ServerSocket(port, 1, InetAddress.getByName("127.0.2.2"))) {
            // The refusal is logged from an event loop, and another class's relay may warn meanwhile: this
            // test's own port is what tells its warning from theirs.
            String ownAddress = "127.0.2.1:" + port;
            List<String> warnings = LogCapture.warnings(LogCapture.capture(BridgeGatewayRelay.class, () -> {
                assertThrows(ExecutionException.class,
                        () -> relay.relayOn("127.0.2.2", List.of()).get(5, TimeUnit.SECONDS));
                LogCapture.awaitRecord(BridgeGatewayRelay.class, Duration.ofSeconds(5),
                        warning -> LogCapture.formatted(warning).contains(ownAddress)
                                && LogCapture.formatted(warning).contains("QUARKUS_HTTP_HOST"), () -> {
                            relay.start();
                            return null;
                        });
            })).stream().filter(warning -> warning.contains(":" + port)).toList();

            assertThat(onBridge.isBound() && onGateway.isBound(), is(true));
            assertThat(warnings, hasSize(1));
            assertThat(warnings.getFirst(), containsString("127.0.2.1:" + port));
        } finally {
            relay.onStop(null);
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * Whether the relay takes a connection on {@code address}, held until the relay ends it: it refuses this caller
     * from a blocking task, which has to be over before a case closes its Vert.x.
     */
    private static boolean connects(String address, int port) {
        try {
            read("127.0.0.1", address, port);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** What the relay sends {@code source}, a loopback address, on {@code address} until it closes the connection. */
    private static String read(String source, String address, int port) throws IOException {
        try (Socket socket = new Socket()) {
            socket.bind(new InetSocketAddress(source, 0));
            socket.connect(new InetSocketAddress(address, port), 1000);
            socket.setSoTimeout(5000);
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static BridgeGatewayRelay relay(Vertx vertx, String apiHost, int port) {
        return relay(vertx, apiHost, port, mock(DockerClient.class, RETURNS_DEEP_STUBS));
    }

    private static BridgeGatewayRelay relay(Vertx vertx, String apiHost, int port, DockerClient docker) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.tls().enabled()).thenReturn(false);
        Config mpConfig = new SmallRyeConfigBuilder().withSources(new PropertiesConfigSource(Map.of(
                "quarkus.http.host", apiHost, "quarkus.http.port", String.valueOf(port)), "test", 400)).build();
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.getDockerClient()).thenReturn(docker);
        Network bridge = network(subnet("127.0.2.0/24"));
        when(bridge.getIpam().getConfig().getFirst().getGateway()).thenReturn("127.0.2.1");
        when(docker.inspectNetworkCmd().withNetworkId("bridge").exec()).thenReturn(bridge);
        when(docker.listNetworksCmd().exec()).thenReturn(List.of());
        return new BridgeGatewayRelay(vertx, config, mpConfig, mock(ContainerDetector.class), lifecycle,
                mock(TrustedNetworkDrivers.class));
    }

    @Test
    void runsOnlyOnALinuxHostListeningOnLoopback() {
        assertThat(BridgeGatewayRelay.shouldRun("Linux", false, "127.0.0.1"), is(true));
        assertThat(BridgeGatewayRelay.shouldRun("Linux", false, "localhost"), is(true));
        assertThat(BridgeGatewayRelay.shouldRun("Linux", true, "127.0.0.1"), is(false));
        assertThat(BridgeGatewayRelay.shouldRun("Linux", false, "0.0.0.0"), is(false));
        assertThat(BridgeGatewayRelay.shouldRun("Mac OS X", false, "127.0.0.1"), is(false));
        assertThat(BridgeGatewayRelay.shouldRun("Windows 11", false, "127.0.0.1"), is(false));
    }

    @Test
    void withoutTlsTheHttpPortIsRelayedEvenWhenItDiffersFromTheFlociPort() {
        assertThat(BridgeGatewayRelay.relayPorts(false, 4566, 4570, 443), equalTo(List.of(4570)));
    }

    @Test
    void withTlsTheProxyPortsAreRelayed() {
        assertThat(BridgeGatewayRelay.relayPorts(true, 4566, 4510, 443), equalTo(List.of(4566, 443)));
        assertThat(BridgeGatewayRelay.relayPorts(true, 4566, 4510, 0), equalTo(List.of(4566)));
        assertThat(BridgeGatewayRelay.relayPorts(true, 443, 4510, 443), equalTo(List.of(443)));
    }

    @Test
    void onlySourcesOnADockerNetworkAreRelayed() {
        List<String> subnets = List.of("172.17.0.0/16", "172.18.0.0/16", "fd00:d0c::/64");

        assertThat(BridgeGatewayRelay.inAnySubnet("172.17.0.5", subnets), is(true));
        assertThat(BridgeGatewayRelay.inAnySubnet("172.18.3.9", subnets), is(true));
        assertThat(BridgeGatewayRelay.inAnySubnet("::ffff:172.17.0.5", subnets), is(true));
        assertThat(BridgeGatewayRelay.inAnySubnet("fd00:d0c::7", subnets), is(true));
        // A LAN neighbour routing 172.17.0.1 through this host.
        assertThat(BridgeGatewayRelay.inAnySubnet("192.168.1.20", subnets), is(false));
        assertThat(BridgeGatewayRelay.inAnySubnet("172.19.0.5", subnets), is(false));
        assertThat(BridgeGatewayRelay.inAnySubnet("192.168.1.20", List.of()), is(false));
    }

    @Test
    void subnetMatchingRejectsWhatIsNotAnIpOrACidr() {
        assertThat(BridgeGatewayRelay.inSubnet("example.com", "172.17.0.0/16"), is(false));
        assertThat(BridgeGatewayRelay.inSubnet("172.17.0.5", "172.17.0.0/x"), is(false));
        assertThat(BridgeGatewayRelay.inSubnet("172.17.0.5", "172.17.0.0/40"), is(false));
        assertThat(BridgeGatewayRelay.inSubnet("10.1.2.3", "0.0.0.0/0"), is(true));
    }

    @Test
    void subnetsAreReadFromEveryBridgeNetwork() {
        Network first = network(subnet("172.17.0.0/16"), subnet(null));
        Network second = network(subnet("172.18.0.0/16"), subnet("fd00:d0c::/64"));
        when(first.getDriver()).thenReturn("bridge");
        when(second.getDriver()).thenReturn("bridge");
        assertThat(BridgeGatewayRelay.subnetsOf(List.of(first, second, mock(Network.class))),
                equalTo(List.of("172.17.0.0/16", "172.18.0.0/16", "fd00:d0c::/64")));
    }

    /** A network that names no driver is trusted only when Floci created it, never as a bridge by default. */
    @Test
    void aNetworkWithoutADriverIsTrustedOnlyWhenFlociCreatedIt() {
        Network unnamed = network(subnet("10.5.0.0/16"));
        Network blank = driven(" ", "10.6.0.0/16");
        Network flocis = flocis(network(subnet("10.7.0.0/16")));

        assertThat(BridgeGatewayRelay.subnetsOf(List.of(unnamed, blank, flocis), Set.of("bridge")),
                equalTo(List.of("10.7.0.0/16")));
        assertThat(BridgeGatewayRelay.subnetsOfCreated(unnamed), equalTo(List.of("10.5.0.0/16")));
    }

    /**
     * A macvlan or ipvlan network on the LAN's own range, such as a home server's, is not Docker's: admitting its
     * subnet would admit the whole LAN. Overlay, host and null networks are left out too; bridges and the driver Floci's
     * VPC networks are made with count.
     */
    @Test
    void onlyBridgeAndTrustedDriverSubnetsAreDockers() {
        assertThat(BridgeGatewayRelay.subnetsOf(List.of(
                        driven("bridge", "172.17.0.0/16"), driven("macvlan", "192.168.1.0/24"),
                        driven("ipvlan", "192.168.2.0/24"), driven("overlay", "10.0.9.0/24"),
                        driven("host", "10.0.10.0/24"), driven("null", "10.0.11.0/24"),
                        flocis(driven("floci-vpc", "10.20.0.0/16"))), Set.of("floci-vpc")),
                equalTo(List.of("172.17.0.0/16", "10.20.0.0/16")));
        assertThat(BridgeGatewayRelay.subnetsOf(List.of(driven("macvlan", "192.168.1.0/24"),
                driven("BRIDGE", "172.18.0.0/16"))), equalTo(List.of("172.18.0.0/16")));
    }

    /**
     * With VPC networks made with macvlan, Floci's own macvlan networks are trusted, but a user's macvlan network on
     * the LAN, which shares the driver and carries no Floci owner label, is not: trusting it would admit the LAN.
     */
    @Test
    void theVpcDriverIsTrustedOnlyForFlocisOwnNetworks() {
        Network usersLan = driven("macvlan", "192.168.1.0/24");
        Network labelledFlociOnly = driven("macvlan", "192.168.3.0/24");
        when(labelledFlociOnly.getLabels()).thenReturn(Map.of("floci", "true"));
        Network flocis = flocis(driven("macvlan", "10.30.0.0/16"));

        assertThat(BridgeGatewayRelay.subnetsOf(List.of(usersLan, labelledFlociOnly, flocis), Set.of("macvlan")),
                equalTo(List.of("10.30.0.0/16")));
    }

    /** A VPC network an older Floci made carries only the owner label it had then, and is still Floci's own. */
    @Test
    void aVpcNetworkWithOnlyTheLegacyOwnerLabelIsStillTrusted() {
        Network legacy = driven("macvlan", "10.40.0.0/16");
        when(legacy.getLabels()).thenReturn(Map.of("floci_vpc_owner_port", "4566"));

        assertThat(BridgeGatewayRelay.subnetsOf(List.of(legacy), Set.of("macvlan")), equalTo(List.of("10.40.0.0/16")));
    }

    /**
     * A macvlan or ipvlan network usually shares its LAN's subnet, so a LAN neighbour would pass as a container: one
     * counts only when Floci made it, and with a driver Floci's networks are made with.
     */
    @Test
    void aNetworkWithAnotherDriverCountsOnlyWhenFlociMadeIt() {
        Network lanMacvlan = network("macvlan", Map.of(), subnet("192.168.1.0/24"));
        Network lanIpvlan = network("ipvlan", Map.of("com.example.stack", "lab"), subnet("192.168.2.0/24"));
        Network flociMacvlan = network("macvlan", Map.of(ContainerStorageHelper.OWNER_LABEL, "floci"),
                subnet("10.40.0.0/16"));
        Network flociIpvlan = network("ipvlan", Map.of(ContainerStorageHelper.OWNER_LABEL, "floci"),
                subnet("10.60.0.0/16"));
        Network driverless = network(null, Map.of(), subnet("10.50.0.0/16"));

        List<Network> networks = List.of(lanMacvlan, lanIpvlan, flociMacvlan, flociIpvlan, driverless,
                bridge(subnet("172.17.0.0/16")));

        List<String> subnets = BridgeGatewayRelay.subnetsOf(networks, Set.of("macvlan"));

        assertThat(subnets, equalTo(List.of("10.40.0.0/16", "172.17.0.0/16")));
        assertThat(BridgeGatewayRelay.inAnySubnet("192.168.1.20", subnets), is(false));
        assertThat(BridgeGatewayRelay.subnetsOf(networks), equalTo(List.of("172.17.0.0/16")));
    }

    private static Network driven(String driver, String cidr) {
        Network network = network(subnet(cidr));
        when(network.getDriver()).thenReturn(driver);
        return network;
    }

    private static Network flocis(Network network) {
        when(network.getLabels()).thenReturn(Map.of(ContainerStorageHelper.OWNER_LABEL, "floci-test"));
        return network;
    }

    @Test
    void gatewayIsTheFirstIpv4Gateway() {
        assertThat(BridgeGatewayRelay.gatewayOf(network(ipam("fd00::1"), ipam("172.17.0.1"))), equalTo("172.17.0.1"));
    }

    @Test
    void noGatewayWhenTheBridgeHasNone() {
        assertThat(BridgeGatewayRelay.gatewayOf(network(ipam(null))), is(nullValue()));
        assertThat(BridgeGatewayRelay.gatewayOf(null), is(nullValue()));
        assertThat(BridgeGatewayRelay.gatewayOf(mock(Network.class)), is(nullValue()));
    }

    private static Network.Ipam.Config ipam(String gateway) {
        Network.Ipam.Config config = mock(Network.Ipam.Config.class);
        when(config.getGateway()).thenReturn(gateway);
        return config;
    }

    private static Network.Ipam.Config subnet(String subnet) {
        Network.Ipam.Config config = mock(Network.Ipam.Config.class);
        when(config.getSubnet()).thenReturn(subnet);
        return config;
    }

    private static Network bridge(Network.Ipam.Config... configs) {
        return network("bridge", Map.of(), configs);
    }

    private static Network network(String driver, Map<String, String> labels, Network.Ipam.Config... configs) {
        Network network = network(configs);
        when(network.getDriver()).thenReturn(driver);
        when(network.getLabels()).thenReturn(labels);
        return network;
    }

    private static Network network(Network.Ipam.Config... configs) {
        Network network = mock(Network.class);
        Network.Ipam ipam = mock(Network.Ipam.class);
        when(network.getIpam()).thenReturn(ipam);
        when(ipam.getConfig()).thenReturn(List.of(configs));
        return network;
    }
}
