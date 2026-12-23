package io.floci.aws.core.common.dns;

import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.RefusingListenerAddresses;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.datagram.DatagramSocket;
import io.vertx.core.net.NetServer;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The embedded DNS server's listeners on the bridge side answer only Docker networks and this host, per packet over
 * UDP and per connection over TCP. 127.0.0.2 stands for the docker0 address, where every peer is refused.
 */
@EnabledOnOs(OS.LINUX)
@ResourceLock(ParallelLocks.PORTS)
class EmbeddedDnsAdmissionTest {

    private final Vertx vertx = Vertx.vertx();

    @AfterEach
    void close() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @SuppressWarnings("unchecked")
    private static EmbeddedDnsServer refusingOnTheBridge() {
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.of());
        Instance<HostListenerAddresses> admission = mock(Instance.class);
        when(admission.isResolvable()).thenReturn(true);
        when(admission.get()).thenReturn(new RefusingListenerAddresses());
        dns.hostListenerAddresses = admission;
        return dns;
    }

    private static boolean answers(String address, int port) throws IOException {
        try (java.net.DatagramSocket client = new java.net.DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
            client.setSoTimeout(1000);
            byte[] request = DnsTestQuery.query(EmbeddedDnsServer.DEFAULT_SUFFIX, 1, 0x1234);
            client.send(new DatagramPacket(request, request.length, InetAddress.getByName(address), port));
            try {
                client.receive(new DatagramPacket(new byte[512], 512));
                return true;
            } catch (SocketTimeoutException unanswered) {
                return false;
            }
        }
    }

    @Test
    void aUdpQueryOnTheBridgeSideFromNoDockerNetworkIsDropped() throws Exception {
        EmbeddedDnsServer dns = refusingOnTheBridge();
        DatagramSocket open = dns.bind(vertx, RefusingListenerAddresses.OPEN, 0, true)
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        DatagramSocket bridge = dns.bind(vertx, RefusingListenerAddresses.BRIDGE, 0, true)
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        try {
            assertEquals(true, answers(RefusingListenerAddresses.OPEN, open.localAddress().port()));
            assertEquals(false, answers(RefusingListenerAddresses.BRIDGE, bridge.localAddress().port()),
                    "a forwarding resolver on the bridge must not answer a LAN neighbour");
        } finally {
            Future.join(open.close(), bridge.close()).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void aTcpConnectionOnTheBridgeSideFromNoDockerNetworkIsClosed() throws Exception {
        NetServer server = DnsTcpListener.listen(vertx, RefusingListenerAddresses.BRIDGE, 0,
                new RefusingListenerAddresses(), (query, sender) -> Future.succeededFuture(query))
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(RefusingListenerAddresses.BRIDGE, server.actualPort()), 1000);
            socket.setSoTimeout(2000);
            assertEquals(-1, socket.getInputStream().read(), "closed before any query is read");
        } finally {
            server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void aTcpConnectionElsewhereStaysOpen() throws Exception {
        NetServer server = DnsTcpListener.listen(vertx, RefusingListenerAddresses.OPEN, 0,
                new RefusingListenerAddresses(), (query, sender) -> Future.succeededFuture(query))
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(RefusingListenerAddresses.OPEN, server.actualPort()), 1000);
            socket.setSoTimeout(500);
            assertThrows(SocketTimeoutException.class, () -> socket.getInputStream().read(),
                    "an admitted connection waits for its query");
        } finally {
            server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * A query only a read of Docker's networks could admit is dropped at once and its source learned in the
     * background, never waited on per packet: a flood of spoofed sources ties up no worker. The client's retry is
     * answered once the source is learned.
     */
    @Test
    void aUdpQueryFromANewSourceIsDroppedAndItsSourceLearnedNotWaitedOn() throws Exception {
        Set<InetAddress> learned = ConcurrentHashMap.newKeySet();
        HostListenerAddresses learning = new HostListenerAddresses(null, () -> "127.0.0.1", null, null,
                address -> false, Map::of, List::of) {
            @Override
            public Verdict verdict(InetAddress local, InetAddress peer) {
                return learned.contains(peer) ? Verdict.ADMIT : Verdict.READ_DOCKER;
            }

            @Override
            public boolean admits(InetAddress local, InetAddress peer) {
                throw new AssertionError("a datagram must never wait for a read");
            }

            @Override
            public void learnInBackground(InetAddress peer) {
                learned.add(peer);
            }
        };
        EmbeddedDnsServer dns = withAdmission(learning);
        DatagramSocket listener = dns.bind(vertx, RefusingListenerAddresses.OPEN, 0, true)
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        try {
            int port = listener.localAddress().port();
            assertEquals(false, answers(RefusingListenerAddresses.OPEN, port), "dropped while its source is unknown");
            assertEquals(Set.of(InetAddress.getByName("127.0.0.1")), learned);
            assertEquals(true, answers(RefusingListenerAddresses.OPEN, port), "the retry is answered");
        } finally {
            listener.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * A UDP query is judged by the datagram verdict, which alone counts refusals of earlier datagrams, whose sources
     * can be forged; the TCP verdict never does.
     */
    @Test
    void aUdpQueryIsJudgedByTheDatagramVerdict() throws Exception {
        HostListenerAddresses datagramRefused = new HostListenerAddresses(null, () -> "127.0.0.1", null, null,
                address -> false, Map::of, List::of) {
            @Override
            public Verdict verdict(InetAddress local, InetAddress peer) {
                return Verdict.ADMIT;
            }

            @Override
            public Verdict datagramVerdict(InetAddress local, InetAddress peer) {
                return Verdict.REFUSE;
            }
        };
        EmbeddedDnsServer dns = withAdmission(datagramRefused);
        DatagramSocket listener = dns.bind(vertx, RefusingListenerAddresses.OPEN, 0, true)
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        try {
            assertEquals(false, answers(RefusingListenerAddresses.OPEN, listener.localAddress().port()),
                    "a source the datagram verdict refuses is dropped");
        } finally {
            listener.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /** Every address the server listens on goes through the shared rule of what is on the bridge side. */
    @Test
    void theServerPutsItsListenerAddressesThroughTheSharedRule() throws Exception {
        Set<String> guarded = ConcurrentHashMap.newKeySet();
        HostListenerAddresses recording = new HostListenerAddresses(null, () -> "127.0.0.1", null, null,
                address -> false, Map::of, List::of) {
            @Override
            public void guardBridgeSide(String address) {
                guarded.add(address);
            }
        };
        EmbeddedDnsServer dns = withAdmission(recording);
        DatagramSocket listener = dns.bind(vertx, RefusingListenerAddresses.BRIDGE, 0, true)
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        try {
            answers(RefusingListenerAddresses.BRIDGE, listener.localAddress().port());
            assertEquals(Set.of(RefusingListenerAddresses.BRIDGE), guarded);
        } finally {
            listener.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @SuppressWarnings("unchecked")
    private static EmbeddedDnsServer withAdmission(HostListenerAddresses addresses) {
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.of());
        Instance<HostListenerAddresses> admission = mock(Instance.class);
        when(admission.isResolvable()).thenReturn(true);
        when(admission.get()).thenReturn(addresses);
        dns.hostListenerAddresses = admission;
        return dns;
    }
}
