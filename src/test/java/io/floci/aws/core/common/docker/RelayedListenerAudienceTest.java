package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static io.floci.aws.core.common.docker.WorkloadVpcsTest.container;
import static io.floci.aws.core.common.docker.WorkloadVpcsTest.ip;
import static io.floci.aws.core.common.docker.WorkloadVpcsTest.network;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@link HostListenerAddresses#behindRelays}: whom a listener in a VPC judges when a client comes through a relay. */
@Timeout(30)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RelayedListenerAudienceTest {

    private static final VpcNetworkOwner X = new VpcNetworkOwner("123456789012", "us-east-1", "vpc-x");
    private static final VpcNetworkOwner Y = new VpcNetworkOwner("123456789012", "us-east-1", "vpc-y");
    private static final VpcResource IN_X = VpcResource.in(X, List.of());
    private static final String FLOCI = "172.18.0.2";
    private static final int PORT = 7001;
    private static final String RELAY = "172.18.0.7";
    private static final String WORKLOAD = "172.18.0.8";
    private static final String CLIENT_IN_X = "10.70.1.5";
    private static final String CLIENT_IN_Y = "10.80.1.5";
    private static final String QUERY = "the client's own first bytes";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final DockerNetworkSubnets known = new DockerNetworkSubnets();
    private final List<Network> networks = new ArrayList<>(List.of(network("shared", "172.18.0.0/16", "172.18.0.1"),
            network("net-x", "10.70.0.0/16", "10.70.0.1"), network("net-y", "10.80.0.0/16", "10.80.0.1")));
    private final List<Container> running = new ArrayList<>(List.of(
            container("relay", Map.of("shared", RELAY, "net-x", "10.70.1.20"), Map.of()),
            container("workload", Map.of("shared", WORKLOAD), Map.of()),
            container("client-x", Map.of("net-x", CLIENT_IN_X), Map.of()),
            container("client-y", Map.of("net-y", CLIENT_IN_Y), Map.of())));
    /** How many of the next reads of Docker's containers fail. */
    private int failures;
    private int containerReads;
    /** The port the relay names its clients to. */
    private int namedPort = PORT;
    private HostListenerAddresses addresses;

    private final EndpointRelays relays = new EndpointRelays() {
        @Override
        public boolean anyTo(int port) {
            return port == namedPort;
        }

        @Override
        public boolean namesClientsTo(String containerId, int port) {
            return port == namedPort && "relay".equals(containerId);
        }
    };

    @BeforeEach
    void setUp() {
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(true);
        known.ownerReader(network -> switch (network.getName()) {
            case "net-x" -> Optional.of(X);
            case "net-y" -> Optional.of(Y);
            default -> Optional.empty();
        });
        addresses = new HostListenerAddresses(config, () -> "127.0.0.1", null, null, Set.of(FLOCI)::contains, Map::of,
                () -> {
                    known.registerOwners(List.copyOf(networks), System.nanoTime());
                    return networks.stream().flatMap(network -> BridgeGatewayRelay.subnetsOfCreated(network).stream())
                            .toList();
                }, known, () -> {
                    containerReads++;
                    if (failures > 0) {
                        failures--;
                        throw new IllegalStateException("daemon down");
                    }
                    return List.copyOf(running);
                }, Optional::empty, List.of(), RoutedVpcs.NONE, ResourceSecurityGroups.NONE);
        // Each look at the clock is a read's gap later, so that no read waits for the one before it.
        AtomicLong clock = new AtomicLong();
        addresses.nanoTime(() -> clock.addAndGet(HostListenerAddresses.READ_GAP_NANOS));
        addresses.guardBridgeSide(FLOCI);
    }

    private ConnectionAdmission listener() {
        return addresses.behindRelays(addresses.forVpc(() -> IN_X), relays);
    }

    /** A connection from {@code peer} that sends {@code sent}, and what the listener is left to read of it. */
    private record Connection(Socket socket, InputStream left) {

        static Connection from(String peer, String sent) throws IOException {
            InputStream in = new ByteArrayInputStream(sent.getBytes(StandardCharsets.US_ASCII));
            Socket socket = mock(Socket.class);
            when(socket.getInetAddress()).thenReturn(ip(peer));
            when(socket.getLocalAddress()).thenReturn(ip(FLOCI));
            when(socket.getLocalPort()).thenReturn(PORT);
            when(socket.getInputStream()).thenReturn(in);
            return new Connection(socket, in);
        }

        String rest() throws IOException {
            return new String(left.readAllBytes(), StandardCharsets.US_ASCII);
        }
    }

    private static String preface(String client) {
        return "PROXY TCP4 " + client + " 10.70.1.20 40112 5432\r\n";
    }

    // Catches: the relay judged in place of its client, which lets in whoever reaches the relay.
    @Test
    void aRelaysClientIsJudgedByItsOwnVpc() throws Exception {
        Connection inX = Connection.from(RELAY, preface(CLIENT_IN_X) + QUERY);
        Connection inY = Connection.from(RELAY, preface(CLIENT_IN_Y) + QUERY);

        assertTrue(listener().admits(inX.socket()));
        assertFalse(listener().admits(inY.socket()));
        assertEquals(QUERY, inX.rest(), "nothing of the client's is read");
    }

    // Catches: a workload that names a client it is not, by a preface of its own.
    @Test
    void aPrefaceOfAnotherContainerIsNotRead() throws Exception {
        running.set(1, container("workload", Map.of("shared", WORKLOAD, "net-y", "10.80.1.8"), Map.of()));
        Connection forged = Connection.from(WORKLOAD, preface(CLIENT_IN_X) + QUERY);
        assertFalse(listener().admits(forged.socket()));

        running.set(1, container("workload", Map.of("shared", WORKLOAD), Map.of()));
        Connection inNoVpc = Connection.from(WORKLOAD, preface(CLIENT_IN_X) + QUERY);
        assertTrue(listener().admits(inNoVpc.socket()), "a workload in no VPC is admitted for itself");
        assertEquals(preface(CLIENT_IN_X) + QUERY, inNoVpc.rest());
    }

    @Test
    void aClientThatDialsTheListenerItselfIsJudgedAsWithoutRelays() throws Exception {
        assertTrue(listener().admits(Connection.from("172.18.0.1", QUERY).socket()), "the network's gateway");
        assertTrue(listener().admits(Connection.from(CLIENT_IN_X, QUERY).socket()));
        assertFalse(listener().admits(Connection.from(CLIENT_IN_Y, QUERY).socket()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "PROXY TCP4 10.70.1.5",
            "PROXY TCP4 10.70.1.5 10.70.1.20 40112 5432\n",
            "PROXY UNKNOWN 10.70.1.5 10.70.1.20 40112 5432\r\n",
            "PROXY TCP4 client.example.com 10.70.1.20 40112 5432\r\n",
            "PROXY TCP4 127.0.0.1 10.70.1.20 40112 5432\r\n",
            "PROXY TCP6 ::1 10.70.1.20 40112 5432\r\n",
            "PROXY TCP4 10.70.1.5 10.70.1.20 40112 5432 more\r\n",
            "PROXY TCP4 10.70.1.5 10.70.1.20 40112 5432 and many more words than any preface of this version may have"
                    + " in it\r\n"
    })
    void aRelayThatNamesNoClientIsRefused(String sent) throws Exception {
        assertFalse(listener().admits(Connection.from(RELAY, sent).socket()));
    }

    // Catches: a relay taken for any workload of its VPC as Docker fails to say which container it is.
    @Test
    void aRelayIsNotTakenForAClientWhileDockerDoesNotAnswer() throws Exception {
        failures = 1;

        assertFalse(listener().admits(Connection.from(RELAY, preface(CLIENT_IN_Y) + QUERY).socket()));
    }

    // Catches: a peer taken for the relay where two networks with address spaces of their own hold its address.
    @Test
    void anAddressAnotherContainerHoldsAsWellIsRefused() throws Exception {
        running.add(container("overlapping", Map.of("elsewhere", RELAY), Map.of()));

        assertFalse(listener().admits(Connection.from(RELAY, preface(CLIENT_IN_X)).socket()));
    }

    // Catches: a read of Docker's containers for each connection to a listener that no relay names clients to.
    @Test
    void withoutARelayToThePortNothingChanges() throws Exception {
        namedPort = PORT + 1;
        Connection direct = Connection.from(CLIENT_IN_X, QUERY);
        ConnectionAdmission clients = addresses.forVpc(() -> IN_X);

        assertTrue(addresses.behindRelays(clients, relays).admits(direct.socket()));
        assertEquals(0, containerReads);
        assertSame(clients, addresses.behindRelays(clients, EndpointRelays.NONE));
    }

    /** What asks by addresses alone gets the answer for the peer itself. */
    @Test
    void byAddressesThePeerItselfIsJudged() {
        ConnectionAdmission clients = mock(ConnectionAdmission.class);
        when(clients.admits(ip(FLOCI), PORT, ip(CLIENT_IN_X))).thenReturn(true);
        when(clients.admits(ip(FLOCI), ip(CLIENT_IN_X))).thenReturn(true);
        when(clients.verdict(ip(FLOCI), ip(CLIENT_IN_X))).thenReturn(ConnectionAdmission.Verdict.READ_DOCKER);
        ConnectionAdmission relayed = addresses.behindRelays(clients, relays);

        assertTrue(relayed.admits(ip(FLOCI), PORT, ip(CLIENT_IN_X)));
        assertTrue(relayed.admits(ip(FLOCI), ip(CLIENT_IN_X)));
        assertEquals(ConnectionAdmission.Verdict.READ_DOCKER, relayed.verdict(ip(FLOCI), ip(CLIENT_IN_X)));
        assertFalse(relayed.admits(ip(FLOCI), PORT, ip(CLIENT_IN_Y)));
    }
}
