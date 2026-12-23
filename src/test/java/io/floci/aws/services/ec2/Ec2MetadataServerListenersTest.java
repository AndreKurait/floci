package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.core.common.docker.NetworkListeners;
import io.floci.aws.core.common.docker.NetworksUnreadable;
import io.floci.aws.core.common.docker.RetryTimer;
import io.floci.aws.testing.ManualRetryTimer;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.floci.aws.testutil.LoopbackAddresses;
import io.floci.core.docker.ContainerDetector;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.vertx.core.Vertx;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.BindException;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The sockets the IMDS server opens, on real addresses of this host. */
@ResourceLock(ParallelLocks.PORTS)
class Ec2MetadataServerListenersTest {

    private static final String SECONDARY_LOOPBACK = LoopbackAddresses.secondary();

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final Vertx vertx = Vertx.vertx();
    private Ec2MetadataServer server;
    private int port;

    @AfterEach
    void close() throws Exception {
        if (server != null) {
            server.stop();
        }
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private Ec2MetadataServer server(Ec2MetadataBindAddresses addresses) throws IOException {
        return server(addresses, null);
    }

    private Ec2MetadataServer server(Ec2MetadataBindAddresses addresses, RetryTimer timer)
            throws IOException {
        port = FreePorts.anyInterfacePort();
        when(config.services().ec2().imdsPort()).thenReturn(port);
        server = new Ec2MetadataServer(vertx, config, null, null, Clock.systemUTC(), null, null, addresses, timer);
        return server;
    }

    private static NetworksUnreadable unreadable(String... known) {
        return new NetworksUnreadable(List.of(known),
                new IllegalStateException("Docker is unreachable"));
    }

    @Test
    void listenersFollowFlociJoiningAndLeavingNetworks() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        CurrentContainerNetworkResolver membership =
                new CurrentContainerNetworkResolver(mock(DockerClient.class), mock(ContainerDetector.class));
        when(addresses.membershipSource()).thenReturn(membership);
        when(addresses.resolve()).thenReturn(List.of("127.0.0.1"));
        server(addresses).start().get(10, TimeUnit.SECONDS);
        assertTrue(accepts("127.0.0.1"));
        assertFalse(accepts(SECONDARY_LOOPBACK));

        when(addresses.resolve()).thenReturn(List.of("127.0.0.1", SECONDARY_LOOPBACK));
        membership.membershipChanged();
        awaitListening(SECONDARY_LOOPBACK);
        assertEquals(Set.of("127.0.0.1", SECONDARY_LOOPBACK), server.listenAddresses());

        when(addresses.resolve()).thenReturn(List.of("127.0.0.1"));
        membership.membershipChanged();
        assertEquals(Set.of("127.0.0.1"), server.listenAddresses());
        awaitRefused(SECONDARY_LOOPBACK);
        assertTrue(accepts("127.0.0.1"));

        server.stop();
        when(addresses.resolve()).thenReturn(List.of("127.0.0.1", SECONDARY_LOOPBACK));
        membership.membershipChanged();
        assertEquals(Set.of(), server.listenAddresses());
        awaitRefused("127.0.0.1");
        server = null;
    }

    /**
     * Every IMDS connection passes the host's listener admission before any route: on a bridge-side address, as the
     * EC2 control network's gateway is, a refused source is closed with no answer, while the API's own loopback
     * address answers an unregistered source with 404. The secondary loopback address stands for the gateway: this
     * host's own clients are admitted on a real bridge-side address, so a refusal cannot come from loopback.
     */
    @Test
    void aSourceTheAdmissionRefusesOnABridgeSideAddressIsClosedBeforeAnyRoute() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        when(addresses.resolve()).thenReturn(List.of("127.0.0.1", SECONDARY_LOOPBACK));
        HostListenerAddresses refusingTheGateway = new HostListenerAddresses(config, () -> "127.0.0.1",
                mock(ContainerDetector.class), mock(DockerBridgeAddress.class), address -> false, Map::of,
                () -> List.of()) {
            @Override
            public Verdict verdict(InetAddress local, InetAddress peer) {
                return SECONDARY_LOOPBACK.equals(local.getHostAddress()) ? Verdict.REFUSE : Verdict.ADMIT;
            }
        };
        server(addresses).hostListeners(refusingTheGateway);
        server.start().get(10, TimeUnit.SECONDS);

        assertEquals(404, status("127.0.0.1"));
        assertThrows(IOException.class, () -> status(SECONDARY_LOOPBACK), "a refused connection is closed");
    }

    /**
     * Decided by the host's listener addresses themselves, on the EC2 control network's gateway put on the bridge
     * side as the network puts it: a source on the control network is admitted, and one on no Docker network, as a LAN
     * host routing the gateway through this host, is not.
     */
    @Test
    void onTheGuardedControlGatewayAnInstanceIsAdmittedAndAStrangerIsNot() throws Exception {
        DockerBridgeAddress bridge = mock(DockerBridgeAddress.class);
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1",
                mock(ContainerDetector.class), bridge, address -> false, Map::of, () -> List.of("172.31.0.0/16"));
        InetAddress gateway = InetAddress.getByName("172.31.0.1");

        addresses.guardBridgeSide("172.31.0.1");

        // Unknown sources wait on a read of Docker's networks, which here names the control network's subnet.
        assertNotEquals(ConnectionAdmission.Verdict.ADMIT, addresses.verdict(gateway,
                InetAddress.getByName("192.0.2.9")));
        assertTrue(addresses.admits(gateway, InetAddress.getByName("172.31.0.12")));
        assertFalse(addresses.admits(gateway, InetAddress.getByName("192.0.2.9")));
    }

    /** The status of a GET to IMDS at {@code address}; an IOException when the connection is closed unanswered. */
    private int status(String address) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(
                "http://" + address + ":" + port + "/latest/meta-data/").toURL().openConnection();
        connection.setConnectTimeout(2000);
        connection.setReadTimeout(5000);
        try {
            return connection.getResponseCode();
        } finally {
            connection.disconnect();
        }
    }

    @Test
    void anAddressDroppedAndWantedAgainAtOnceListensAgain() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        when(addresses.resolve()).thenReturn(List.of("127.0.0.1", SECONDARY_LOOPBACK));
        server(addresses).start().get(10, TimeUnit.SECONDS);

        for (int round = 0; round < 5; round++) {
            when(addresses.resolve()).thenReturn(List.of("127.0.0.1"));
            server.syncListeners();
            when(addresses.resolve()).thenReturn(List.of("127.0.0.1", SECONDARY_LOOPBACK));
            server.syncListeners().get(10, TimeUnit.SECONDS);

            assertEquals(Set.of("127.0.0.1", SECONDARY_LOOPBACK), server.listenAddresses());
            assertTrue(accepts(SECONDARY_LOOPBACK), "secondary loopback does not listen after round " + round);
        }
    }

    @Test
    void aRebindRefusedThroughEveryRetryFailsAndDropsTheAddress() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        when(addresses.resolve()).thenReturn(List.of("127.0.0.1", SECONDARY_LOOPBACK));
        server(addresses).start().get(10, TimeUnit.SECONDS);
        when(addresses.resolve()).thenReturn(List.of("127.0.0.1"));
        server.syncListeners().get(10, TimeUnit.SECONDS);
        InetSocketAddress dropped = new InetSocketAddress(SECONDARY_LOOPBACK, port);
        ServerSocket[] holder = new ServerSocket[1];
        await("release of " + dropped).atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(10))
                .ignoreException(BindException.class)
                .until(() -> (holder[0] = new ServerSocket(port, 50, dropped.getAddress())) != null);

        try (ServerSocket held = holder[0]) {
            when(addresses.resolve()).thenReturn(List.of("127.0.0.1", SECONDARY_LOOPBACK));
            ExecutionException refused = assertThrows(ExecutionException.class,
                    () -> server.syncListeners().get(10, TimeUnit.SECONDS));

            assertInstanceOf(BindException.class, refused.getCause());
            assertEquals(Set.of("127.0.0.1"), server.listenAddresses());
            assertTrue(held.isBound());
        }
    }

    @Test
    void theApiListenerOpensWhenTheFirstNetworkReadFails() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        doThrow(unreadable("127.0.0.1")).when(addresses).resolve();
        ManualRetryTimer timer = new ManualRetryTimer();

        assertTrue(server(addresses, timer).start().handle((ok, failure) -> failure != null)
                .get(10, TimeUnit.SECONDS));

        // start() fails only once the listeners it could open are open.
        assertEquals(Set.of("127.0.0.1"), server.listenAddresses());
        assertTrue(accepts("127.0.0.1"));
        assertEquals(List.of(NetworkListeners.FIRST_NETWORK_RETRY), timer.delays());
    }

    @Test
    void networkListenersOpenWhenARetriedReadSucceeds() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        doThrow(unreadable("127.0.0.1")).when(addresses).resolve();
        ManualRetryTimer timer = new ManualRetryTimer();
        server(addresses, timer).start().handle((ok, failure) -> null).get(10, TimeUnit.SECONDS);
        for (int failure = 1; failure < 7; failure++) {
            timer.fire();
        }
        assertEquals(List.of(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4),
                Duration.ofSeconds(8), Duration.ofSeconds(16), Duration.ofSeconds(30), Duration.ofSeconds(30)),
                timer.delays());
        assertEquals(Set.of("127.0.0.1"), server.listenAddresses());

        doReturn(List.of("127.0.0.1", SECONDARY_LOOPBACK)).when(addresses).resolve();
        timer.fire();

        assertEquals(Set.of("127.0.0.1", SECONDARY_LOOPBACK), server.listenAddresses());
        awaitListening(SECONDARY_LOOPBACK);
        assertEquals(7, timer.delays().size(), "a successful read schedules no retry");

        // The next failure starts again from the shortest wait, and keeps the network listener.
        doThrow(unreadable("127.0.0.1")).when(addresses).resolve();
        server.syncListeners().handle((ok, failure) -> null).get(10, TimeUnit.SECONDS);
        assertEquals(NetworkListeners.FIRST_NETWORK_RETRY, timer.delays().get(7));
        assertEquals(Set.of("127.0.0.1", SECONDARY_LOOPBACK), server.listenAddresses());
    }

    @Test
    void aSuccessfulSyncOrStopCancelsThePendingRetry() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        doThrow(unreadable("127.0.0.1")).when(addresses).resolve();
        ManualRetryTimer timer = new ManualRetryTimer();
        server(addresses, timer).start().handle((ok, failure) -> null).get(10, TimeUnit.SECONDS);

        doReturn(List.of("127.0.0.1")).when(addresses).resolve();
        server.syncListeners().get(10, TimeUnit.SECONDS);
        assertTrue(timer.latestCancelled(), "a successful sync cancels the retry");

        doThrow(unreadable("127.0.0.1")).when(addresses).resolve();
        server.syncListeners().handle((ok, failure) -> null).get(10, TimeUnit.SECONDS);
        assertFalse(timer.latestCancelled());
        server.stop();
        assertTrue(timer.latestCancelled(), "stop cancels the retry");
        assertEquals(Set.of(), server.listenAddresses());
        server = null;
    }

    @Test
    void listenersStayWhenFlocisNetworksCannotBeRead() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        CurrentContainerNetworkResolver membership =
                new CurrentContainerNetworkResolver(mock(DockerClient.class), mock(ContainerDetector.class));
        when(addresses.membershipSource()).thenReturn(membership);
        when(addresses.resolve()).thenReturn(List.of("127.0.0.1", SECONDARY_LOOPBACK));
        server(addresses, new ManualRetryTimer()).start().get(10, TimeUnit.SECONDS);

        when(addresses.resolve()).thenThrow(unreadable("127.0.0.1"));
        assertTrue(server.syncListeners().handle((ok, failure) -> failure != null).get(10, TimeUnit.SECONDS));
        membership.membershipChanged();

        assertEquals(Set.of("127.0.0.1", SECONDARY_LOOPBACK), server.listenAddresses());
        assertTrue(accepts(SECONDARY_LOOPBACK));
    }

    @Test
    void aListenerThatCannotOpenIsRetriedAtTheNextChange() throws Exception {
        Ec2MetadataBindAddresses addresses = mock(Ec2MetadataBindAddresses.class);
        when(addresses.resolve()).thenReturn(List.of("127.0.0.1", DocumentationRanges.unbindableAddress()));
        Ec2MetadataServer server = server(addresses);

        assertTrue(server.start().handle((ok, failure) -> failure != null).get(10, TimeUnit.SECONDS));
        assertEquals(Set.of("127.0.0.1"), server.listenAddresses());
        assertTrue(accepts("127.0.0.1"));
    }

    /**
     * Natively, with the API on loopback, IMDS listens on loopback and the docker0 bridge alone: no other address of
     * this host, its LAN address among them, accepts a connection on the IMDS port.
     */
    @Test
    void nativelyWithALoopbackApiNothingListensBeyondLoopbackAndTheBridge() throws Exception {
        when(config.services().ec2().imdsHost()).thenReturn(Optional.empty());
        when(config.dns().bridgeListenerEnabled()).thenReturn(true);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(false);
        Config mp = new SmallRyeConfigBuilder()
                .withSources(new PropertiesConfigSource(Map.of("quarkus.http.host", "127.0.0.1"), "test", 400))
                .build();
        DockerBridgeAddress bridge = new DockerBridgeAddress();
        Optional<String> bridgeAddress = bridge.resolve();
        server(new Ec2MetadataBindAddresses(config, mp, detector, bridge,
                mock(CurrentContainerNetworkResolver.class))).start().get(10, TimeUnit.SECONDS);

        Set<String> expected = new HashSet<>(Set.of("127.0.0.1"));
        bridgeAddress.ifPresent(expected::add);
        assertEquals(expected, server.listenAddresses());
        assertTrue(accepts("127.0.0.1"));
        List<String> others = new ArrayList<>();
        for (NetworkInterface nic : NetworkInterface.networkInterfaces().toList()) {
            for (InetAddress address : nic.inetAddresses().toList()) {
                if (address instanceof Inet4Address && !address.isLoopbackAddress()
                        && !bridgeAddress.orElse("").equals(address.getHostAddress())) {
                    others.add(address.getHostAddress());
                }
            }
        }
        for (String other : others) {
            assertFalse(accepts(other), "IMDS accepted on " + other + ":" + port);
        }
    }

    private boolean accepts(String address) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), 1000);
            return true;
        } catch (IOException refused) {
            return false;
        }
    }

    private void awaitListening(String address) throws InterruptedException {
        for (int attempt = 0; attempt < 100 && !accepts(address); attempt++) {
            Thread.sleep(50);
        }
        assertTrue(accepts(address), address + " never listened");
    }

    private void awaitRefused(String address) throws InterruptedException {
        for (int attempt = 0; attempt < 100 && accepts(address); attempt++) {
            Thread.sleep(50);
        }
        assertFalse(accepts(address), address + " still listens");
    }
}
