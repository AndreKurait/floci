package io.floci.aws.config;

import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Timeout(20)
@ResourceLock(ParallelLocks.PORTS)
class TlsProxyPublicPeerTest {
    private Vertx vertx;
    private TlsProxyServer proxy;
    private int port;
    private int backendPort;
    private volatile int expectedLength = PAYLOAD.length;
    private final PublicApiProxySources sources = new PublicApiProxySources();
    private final Object owner = new Object();
    private final BlockingQueue<Observed> received = new LinkedBlockingQueue<>();
    private final AtomicInteger backendConnections = new AtomicInteger();
    private static final byte[] PAYLOAD = {0x16, 3, 3, 0, 6, 0, 1, (byte) 255, 4, 5, 6};

    @BeforeEach
    void start() throws Exception {
        vertx = Vertx.vertx();
        NetServer backend = vertx.createNetServer(new NetServerOptions().setUseProxyProtocol(true))
                .connectHandler(socket -> {
                    backendConnections.incrementAndGet();
                    Buffer payload = Buffer.buffer();
                    socket.handler(bytes -> {
                        payload.appendBuffer(bytes);
                        if (payload.length() >= expectedLength) {
                            received.add(new Observed(socket.remoteAddress().hostAddress(),
                                    socket.remoteAddress().port(), socket.localAddress().hostAddress(),
                                    socket.localAddress().port(), payload.getBytes()));
                            socket.write(payload).onSuccess(ignored -> socket.close());
                        }
                    });
                }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        backendPort = backend.actualPort();
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        port = FreePorts.anyInterfacePort();
        when(config.port()).thenReturn(port);
        when(config.tls().enabled()).thenReturn(true);
        when(config.tls().httpsPort()).thenReturn(port);
        proxy = new TlsProxyServer(vertx, config, "127.0.0.1", backend.actualPort(), backend.actualPort(), sources);
        sources.register(owner, "127.0.0.1", Set.of("172.18.1.10", "172.18.1.11"));
    }

    @AfterEach
    void stop() throws Exception {
        if (proxy != null) {
            proxy.stop();
        }
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void fragmentedPrefacesKeepDistinctCallersAndExactBinaryTraffic() throws Exception {
        for (String caller : Set.of("172.18.1.10", "172.18.1.11")) {
            try (Socket socket = connect()) {
                byte[] preface = preface(caller).getBytes(StandardCharsets.US_ASCII);
                for (byte value : preface) {
                    socket.getOutputStream().write(value);
                    socket.getOutputStream().flush();
                }
                socket.getOutputStream().write(PAYLOAD);
                socket.getOutputStream().flush();
                Observed observation = received.poll(5, TimeUnit.SECONDS);
                assertNotNull(observation);
                assertEquals(caller, observation.address());
                assertEquals(49152, observation.port());
                assertArrayEquals(PAYLOAD, observation.payload());
                assertArrayEquals(PAYLOAD, socket.getInputStream().readNBytes(PAYLOAD.length));
            }
        }
    }

    @Test
    void unknownCallerCannotReachTheBackend() throws Exception {
        try (Socket socket = connect()) {
            socket.getOutputStream().write((preface("172.18.1.99")).getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            assertEquals(-1, socket.getInputStream().read());
            assertTrue(received.isEmpty());
        }
    }

    @Test
    void nativeAlbHttpPreservesTheOriginalDestinationOverTheBackendSocket() throws Exception {
        sources.register(owner, "127.0.0.1", Map.of("192.0.2.2", Set.of("172.18.1.10")));
        byte[] request = "GET / HTTP/1.1\r\nHost: owned.example.test\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        expectedLength = request.length;
        try (Socket socket = connect()) {
            socket.getOutputStream().write(
                    "PROXY TCP4 172.18.1.10 192.0.2.2 49152 80\r\n".getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().write(request);
            socket.getOutputStream().flush();
            Observed observation = received.poll(5, TimeUnit.SECONDS);
            assertNotNull(observation, "The admitted HTTP request must reach the loopback backend");
            assertEquals("192.0.2.2", observation.destination());
            assertEquals(80, observation.destinationPort());
            assertEquals("172.18.1.10", observation.address());
            assertArrayEquals(request, observation.payload());
            assertArrayEquals(request, socket.getInputStream().readNBytes(request.length));
        }
    }

    @Test
    void nativeAlbRejectsTlsOnHttpAndPlaintextOnHttpsBeforeContactingAnyBackend() throws Exception {
        sources.register(owner, "127.0.0.1", Map.of("192.0.2.2", Set.of("172.18.1.10")));
        for (int destination : Set.of(80, 443)) {
            try (Socket socket = connect()) {
                socket.getOutputStream().write(("PROXY TCP4 172.18.1.10 192.0.2.2 49152 "
                        + destination + "\r\n").getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().write(destination == 80 ? PAYLOAD
                        : "GET / HTTP/1.1\r\nHost: owned.example.test\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                assertEquals(-1, socket.getInputStream().read());
                assertTrue(received.isEmpty());
                assertEquals(0, backendConnections.get(), "Wrong-protocol traffic must not contact the backend");
            }
        }
    }

    @Test
    void excessivePrefaceIsClosedWithoutBackendTraffic() throws Exception {
        try (Socket socket = connect()) {
            socket.getOutputStream().write(("PROXY " + "x".repeat(110)).getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            assertEquals(-1, socket.getInputStream().read());
            assertTrue(received.isEmpty());
        }
    }

    @Test
    void directUntrustedPeerCannotReplaceItsSocketIdentity() throws Exception {
        sources.revoke(owner);
        byte[] forged = preface("172.18.1.10").getBytes(StandardCharsets.US_ASCII);
        expectedLength = forged.length;
        try (Socket socket = connect()) {
            socket.getOutputStream().write(forged);
            socket.getOutputStream().flush();
            Observed observation = received.poll(5, TimeUnit.SECONDS);
            assertNotNull(observation);
            assertEquals("127.0.0.1", observation.address());
            assertEquals(socket.getLocalPort(), observation.port());
            assertTrue(Arrays.equals(forged, observation.payload()),
                    "an untrusted claim remains payload and cannot become transport identity");
        }
    }

    @Test
    void anIncompleteTrustedPrefaceTimesOutWithoutBackendTraffic() throws Exception {
        try (Socket socket = connect()) {
            socket.setSoTimeout(8000);
            long start = System.nanoTime();
            socket.getOutputStream().write("PROXY TCP4 ".getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            assertEquals(-1, socket.getInputStream().read());
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= 4500);
            assertTrue(received.isEmpty());
        }
    }

    // A connection from a managed source is decided by its source: no route for server names is asked about it, not
    // one added ahead of the others for names a resource owns either. So a route that admits a client by its address
    // is never given the address of the bridge that carries the client. A plain connection is offered to the route.
    @Test
    void aManagedSourceIsNeverOfferedToAServerNameRoute() throws Exception {
        proxy.stop();
        int[] ports = FreePorts.anyInterfacePorts(2);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.port()).thenReturn(ports[0]);
        when(config.tls().enabled()).thenReturn(true);
        when(config.tls().httpsPort()).thenReturn(ports[1]);
        when(config.baseUrl()).thenReturn("http://localhost:" + ports[0]);
        proxy = new TlsProxyServer(vertx, config, "127.0.0.1", backendPort, backendPort, sources);
        port = proxy.boundAwsHttpsPort().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        BlockingQueue<String> asked = new LinkedBlockingQueue<>();
        proxy.routeOwnedServerNames(listenPort -> true, new TlsProxyServer.ServerNameRoute() {
            @Override
            public TlsProxyServer.ServerNameTarget resolve(int listenPort, String serverName, boolean allowAliases) {
                return resolve(listenPort, serverName, allowAliases, null);
            }

            @Override
            public TlsProxyServer.ServerNameTarget resolve(int listenPort, String serverName, boolean allowAliases,
                                                           String client) {
                asked.add(serverName + " from " + client);
                return TlsProxyServer.ServerNameTarget.REFUSED;
            }
        });
        byte[] hello = TlsClientHelloUpstreamTest.clientHello("api.gr7.us-east-1.eks.example.test").getBytes();
        expectedLength = hello.length;

        try (Socket socket = connect()) {
            socket.getOutputStream().write(preface("172.18.1.10").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().write(hello);
            socket.getOutputStream().flush();
            Observed observation = received.poll(5, TimeUnit.SECONDS);
            assertNotNull(observation, "a managed source's connection goes where its bridge sends it");
            assertEquals("172.18.1.10", observation.address());
            assertArrayEquals(hello, observation.payload());
        }
        assertTrue(asked.isEmpty(), "no route was asked about a managed source: " + asked);

        sources.revoke(owner);
        try (Socket socket = connect()) {
            socket.getOutputStream().write(hello);
            socket.getOutputStream().flush();
            assertEquals(-1, socket.getInputStream().read(), "the route refuses a plain connection it is asked about");
        }
        assertEquals("api.gr7.us-east-1.eks.example.test from 127.0.0.1", asked.poll(5, TimeUnit.SECONDS));
    }

    private Socket connect() throws Exception {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
        socket.setSoTimeout(5000);
        return socket;
    }

    private static String preface(String address) {
        return "PROXY TCP4 " + address + " 192.0.2.1 49152 443\r\n";
    }

    private record Observed(String address, int port, String destination, int destinationPort, byte[] payload) {}
}
