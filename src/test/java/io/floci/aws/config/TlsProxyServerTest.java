package io.floci.aws.config;

import io.floci.aws.config.TlsProxyServer.ServerNameTarget;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TcpListenerProbe;
import io.floci.aws.testutil.FreePorts;
import io.floci.aws.testutil.LoopbackAddresses;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.core.net.NetServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link TlsProxyServer}'s multi-port binding and first-byte protocol detection.
 *
 * <p>Uses ephemeral ports for the public port, the AWS-HTTPS port, and the stub HTTP/HTTPS
 * backends, so nothing privileged (443) is bound and the test never collides with a running
 * Floci. The stub backends simply emit a marker on connect; the proxy pipes it back, letting
 * the test assert which backend a given first byte was routed to.
 */
@ResourceLock(ParallelLocks.TLS_CONFIG)
@ResourceLock(ParallelLocks.PORTS)
class TlsProxyServerTest {

    private static final String SECONDARY_LOOPBACK = LoopbackAddresses.secondary();

    /** TLS ClientHello content type — the first byte the proxy keys protocol detection on. */
    private static final byte TLS_HANDSHAKE = 0x16;

    private Vertx vertx;
    private TlsProxyServer proxy;
    private NetServer httpBackend;
    private NetServer httpsBackend;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
    }

    @AfterEach
    void tearDown() {
        if (proxy != null) {
            proxy.stop();
        }
        closeBackend(httpBackend);
        closeBackend(httpsBackend);
        vertx.close();
    }

    private static EmulatorConfig configWith(boolean tlsEnabled, int publicPort, int awsHttpsPort) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.TlsConfig tls = mock(EmulatorConfig.TlsConfig.class);
        when(config.port()).thenReturn(publicPort);
        when(config.baseUrl()).thenReturn("http://base.example.test:4566");
        when(config.hostname()).thenReturn(Optional.of("api.example.test"));
        when(config.dns()).thenReturn(mock(EmulatorConfig.DnsConfig.class));
        when(config.services()).thenReturn(mock(EmulatorConfig.ServicesConfig.class));
        when(config.services().lambda()).thenReturn(mock(EmulatorConfig.LambdaServiceConfig.class));
        when(config.services().iot()).thenReturn(mock(EmulatorConfig.IotServiceConfig.class));
        when(config.docker()).thenReturn(mock(EmulatorConfig.DockerConfig.class));
        when(config.tls()).thenReturn(tls);
        when(tls.enabled()).thenReturn(tlsEnabled);
        when(tls.httpsPort()).thenReturn(awsHttpsPort);
        when(config.security()).thenReturn(mock(EmulatorConfig.SecurityConfig.class));
        return config;
    }

    @Test
    void listenPorts_includesPublicAndAwsHttpsPort() {
        proxy = new TlsProxyServer(vertx, configWith(false, 4566, 443), "127.0.0.1", 4510, 4511, new ProxyPeerAddresses());
        assertEquals(Set.of(4566, 443), proxy.listenPorts());
    }

    @Test
    void listenPorts_dropsAwsHttpsPortWhenZero() {
        proxy = new TlsProxyServer(vertx, configWith(false, 4566, 0), "127.0.0.1", 4510, 4511, new ProxyPeerAddresses());
        assertEquals(Set.of(4566), proxy.listenPorts());
    }

    @Test
    void listenPorts_dedupesWhenAwsHttpsPortEqualsPublic() {
        proxy = new TlsProxyServer(vertx, configWith(false, 4566, 4566), "127.0.0.1", 4510, 4511, new ProxyPeerAddresses());
        assertEquals(Set.of(4566), proxy.listenPorts());
    }

    /**
     * The proxy accepts connections to an address only where its listeners bind: the configured host itself, or a
     * wildcard that covers it ({@code ::} every address, {@code 0.0.0.0} every IPv4 one). A loopback host leaves out
     * the Docker bridge address Floci's DNS also answers on.
     */
    @Test
    void listensOnOnlyTheAddressesItsHostCovers() {
        proxy = new TlsProxyServer(vertx, configWith(false, 4566, 443), "127.0.0.1", 4510, 4511, new ProxyPeerAddresses());
        assertTrue(proxy.listensOn("127.0.0.1"));
        assertFalse(proxy.listensOn("172.17.0.1"));
        assertFalse(proxy.listensOn(null));

        proxy = new TlsProxyServer(vertx, configWith(false, 4566, 443), "0.0.0.0", 4510, 4511, new ProxyPeerAddresses());
        assertTrue(proxy.listensOn("172.17.0.1"));
        assertTrue(proxy.listensOn("10.0.0.114"));
        assertFalse(proxy.listensOn("fd00::114"));

        proxy = new TlsProxyServer(vertx, configWith(false, 4566, 443), "::", 4510, 4511, new ProxyPeerAddresses());
        assertTrue(proxy.listensOn("172.17.0.1"));
        assertTrue(proxy.listensOn("[FD00::114]"));

        proxy = new TlsProxyServer(vertx, configWith(false, 4566, 443), "10.0.0.114", 4510, 4511, new ProxyPeerAddresses());
        assertTrue(proxy.listensOn("10.0.0.114"));
        assertFalse(proxy.listensOn("172.17.0.1"));
    }

    /** A load balancer or cluster can have a name on the AWS HTTPS port, and none on Floci's own. */
    @Test
    @Timeout(20)
    void tlsEndsAtTheApiWhereNobodyElseClaimsTheName() throws IOException {
        int[] ports = FreePorts.anyInterfacePorts(3);
        int own = ports[0];
        int aws = ports[1];
        proxy = new TlsProxyServer(vertx, configWith(true, own, aws), "127.0.0.1", 4510, 4511,
                new ProxyPeerAddresses());
        assertTrue(proxy.servesApiOverTls(aws, "balancer.example.test"));

        proxy.routeServerNames(port -> true, (port, name, allowAliases) ->
                name.equals("balancer.example.test") || name.equals("short")
                        ? new ServerNameTarget(4512, "listener") : null);
        assertTrue(proxy.registerTlsRoute(aws, this, host -> "shared.example.com".equals(host) ? 4513 : 0));
        for (String claimed : List.of("balancer.example.test", "Balancer.Example.Test.", "short",
                "shared.example.com")) {
            assertFalse(proxy.servesApiOverTls(aws, claimed), claimed);
            assertTrue(proxy.servesApiOverTls(own, claimed), claimed);
        }
        for (String other : List.of("localhost", "127.0.0.1", "[::1]", "other.example.com")) {
            assertTrue(proxy.servesApiOverTls(aws, other), other);
        }
        assertFalse(proxy.servesApiOverTls(ports[2], "localhost"));
    }

    @Test
    void ofAnotherHostsAddressesNoneIsFlocis() throws IOException {
        proxy = new TlsProxyServer(vertx, configWith(false, 4566, 443), "0.0.0.0", 4510, 4511,
                new ProxyPeerAddresses());
        for (String own : List.of("127.0.0.1", "127.0.0.2", "::1")) {
            assertTrue(proxy.listensOnOwn(InetAddress.getByName(own)), own);
            assertTrue(proxy.apiListensOnOwn(InetAddress.getByName(own)), own);
        }
        for (String other : List.of("192.0.2.1", "2001:db8::1")) {
            assertFalse(proxy.listensOnOwn(InetAddress.getByName(other)), other);
            assertFalse(proxy.apiListensOnOwn(InetAddress.getByName(other)), other);
        }

        proxy = new TlsProxyServer(vertx, configWith(false, 4566, 443), "127.0.0.1", 4510, 4511,
                new ProxyPeerAddresses());
        assertTrue(proxy.listensOnOwn(InetAddress.getByName("127.0.0.1")));
        assertFalse(proxy.listensOnOwn(InetAddress.getByName("::1")));
    }

    /** With TLS on, the API's own listener is on loopback, wherever the proxy listens. */
    @Test
    void theApisOwnListenerIsOnLoopbackBehindTheProxy() throws IOException {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        InetAddress other = InetAddress.getByName("127.0.0.2");
        proxy = new TlsProxyServer(vertx, configWith(false, 4566, 443), "127.0.0.2", 4510, 4511,
                new ProxyPeerAddresses());
        assertFalse(proxy.apiListensOnOwn(loopback));
        assertTrue(proxy.apiListensOnOwn(other));

        proxy = new TlsProxyServer(vertx, configWith(true, FreePorts.loopbackIpv4Port(), 0), "127.0.0.2", 4510, 4511,
                new ProxyPeerAddresses());
        assertTrue(proxy.apiListensOnOwn(loopback));
        assertFalse(proxy.apiListensOnOwn(other));
    }

    @Test
    @Timeout(20)
    void bindsTheConfiguredHost_notEveryInterface() throws Exception {
        InetAddress external = nonLoopbackIpv4();
        assumeTrue(external != null, "needs a non-loopback IPv4 interface");
        int publicPort = FreePorts.anyInterfacePort();

        proxy = new TlsProxyServer(vertx, configWith(true, publicPort, 0), "127.0.0.1", 4510, 4511, new ProxyPeerAddresses());

        awaitListening(publicPort);
        assertFalse(TcpListenerProbe.accepts(new InetSocketAddress(external, publicPort)),
                "a proxy configured for 127.0.0.1 must not be reachable on " + external.getHostAddress());
    }

    @Test
    @Timeout(20)
    void nonLoopbackHostWithoutConsent_refusesToListen() throws Exception {
        int publicPort = FreePorts.anyInterfacePort();

        // The proxy can only listen through the Vert.x it is handed. One it never touches proves
        // that no bind was started, now or later, which a wait could only make likely.
        Vertx untouched = mock(Vertx.class);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new TlsProxyServer(untouched, configWith(true, publicPort, 0), "0.0.0.0", 4510, 4511));

        assertTrue(e.getMessage().contains("FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE"), e.getMessage());
        verifyNoInteractions(untouched);
        assertFalse(portAccepts(publicPort), "a refused proxy must not listen");
    }

    @Test
    @Timeout(20)
    void nonLoopbackHostWithConsent_listens() throws Exception {
        int publicPort = FreePorts.anyInterfacePort();
        EmulatorConfig config = configWith(true, publicPort, 0);
        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);

        proxy = new TlsProxyServer(vertx, config, "0.0.0.0", 4510, 4511, new ProxyPeerAddresses());

        awaitListening(publicPort);
    }

    @Test
    @Timeout(20)
    void bindsBothPorts_andRoutesByFirstByte() throws Exception {
        httpBackend = startMarkerBackend("PLAIN");
        httpsBackend = startMarkerBackend("TLS");
        int[] ports = FreePorts.anyInterfacePorts(2);
        int publicPort = ports[0];
        int awsHttpsPort = ports[1];

        proxy = new TlsProxyServer(vertx, configWith(true, publicPort, awsHttpsPort), "127.0.0.1",
                httpBackend.actualPort(), httpsBackend.actualPort(), new ProxyPeerAddresses());

        // Public port: TLS ClientHello → HTTPS backend; anything else → HTTP backend.
        assertEquals("TLS", roundTrip(publicPort, TLS_HANDSHAKE));
        assertEquals("PLAIN", roundTrip(publicPort, (byte) 'G'));
        // AWS-HTTPS port: same protocol detection as the public port.
        assertEquals("TLS", roundTrip(awsHttpsPort, TLS_HANDSHAKE));
        assertEquals("PLAIN", roundTrip(awsHttpsPort, (byte) 'G'));
    }

    /** All of Floci's traffic passes the proxy, so a client that fills one of its threads must not be everybody's wait. */
    @Test
    @Timeout(40)
    void aConnectionThatFillsItsThreadLeavesTheOthersServed() throws Exception {
        // On event loops of its own, so that only the proxy's thread is the busy one.
        Vertx elsewhere = Vertx.vertx();
        CountDownLatch filled = new CountDownLatch(1);
        CountDownLatch over = new CountDownLatch(1);
        try {
            httpBackend = startMarkerBackend(elsewhere, "PLAIN", "127.0.0.1");
            int[] ports = FreePorts.anyInterfacePorts(2);
            proxy = new TlsProxyServer(vertx, configWith(true, ports[0], ports[1]), "127.0.0.1",
                    httpBackend.actualPort(), 4511, new ProxyPeerAddresses());
            proxy.routeServerNames(port -> true, (port, name, allowAliases) -> {
                filled.countDown();
                try {
                    assertTrue(over.await(30, TimeUnit.SECONDS), "the test ends the wait");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            });
            awaitListening(ports[1]);
            try (Socket busy = new Socket("127.0.0.1", ports[1])) {
                busy.getOutputStream().write(TlsClientHelloTest.clientHello("busy.example.test").getBytes());
                busy.getOutputStream().flush();
                assertTrue(filled.await(10, TimeUnit.SECONDS), "the first connection keeps its thread");

                // The threads take turns, so a connection whose turn is the busy one's waits, and the next is served.
                await().pollInterval(Duration.ofMillis(10)).atMost(Duration.ofSeconds(15))
                        .until(() -> answersPlainly(ports[1]));
            }
        } finally {
            over.countDown();
            elsewhere.close();
        }
    }

    @Test
    @Timeout(20)
    void stopGivesBothPortsBack() throws Exception {
        int[] ports = FreePorts.anyInterfacePorts(2);
        proxy = new TlsProxyServer(vertx, configWith(true, ports[0], ports[1]), "127.0.0.1", 4510, 4511,
                new ProxyPeerAddresses());
        awaitListening(ports[0]);
        awaitListening(ports[1]);

        proxy.stop();

        for (int port : ports) {
            await().atMost(Duration.ofSeconds(10)).until(() -> !portAccepts(port));
        }
    }

    @Test
    @Timeout(20)
    void awsHttpsPort_routesAKnownServerNameAndLeavesTheRestToFloci() throws Exception {
        httpBackend = startMarkerBackend("PLAIN");
        httpsBackend = startMarkerBackend("TLS");
        NetServer albBackend = startMarkerBackend("ALB");
        try {
            int[] ports = FreePorts.anyInterfacePorts(2);
            int publicPort = ports[0];
            int awsHttpsPort = ports[1];
            EmulatorConfig config = configWith(true, publicPort, awsHttpsPort);
            // The IoT endpoint host reaches the proxy through IoT's TlsHostnameContributor.
            proxy = new TlsProxyServer(vertx, config, "127.0.0.1",
                    httpBackend.actualPort(), httpsBackend.actualPort(),
                    TlsProxyServer.ClientHelloDeadline.after(vertx, 5_000),
                    key -> "floci.services.iot.endpoint-address".equals(key)
                            ? Optional.of("  MQTT.example.test:8443  ") : Optional.empty(),
                    List.of(), new ProxyPeerAddresses());
            proxy.routeServerNames(port -> true, (port, name, allowAliases) -> port == awsHttpsPort && allowAliases
                    && !name.equals("other.example.test") ? new ServerNameTarget(albBackend.actualPort(), "listener") : null);

            assertEquals("ALB", roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello("ALB.example.test").getBytes()));
            assertEquals("TLS", roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello("other.example.test").getBytes()));
            assertEquals("TLS", roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello(null).getBytes()));
            for (String endpoint : Set.of("localhost.floci.io", "api.example.test", "base.example.test",
                    "host.docker.internal", "sqs.us-east-1.localhost.floci.io", "mqtt.example.test")) {
                assertEquals("TLS", roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello(endpoint).getBytes()),
                        endpoint);
            }
            assertEquals("PLAIN", roundTrip(awsHttpsPort, new byte[]{(byte) 'G'}));
            assertEquals("TLS", roundTrip(publicPort, TlsClientHelloTest.clientHello("alb.example.test").getBytes()),
                    "the public port never routes by server name");
        } finally {
            closeBackend(albBackend);
        }
    }

    /** Load balancers and EKS each add a route: a name either claims goes to its target, on the host it names. */
    @Test
    @Timeout(20)
    void awsHttpsPort_eachRouteClaimsItsOwnNamesOnTheHostItsTargetNames() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        NetServer albBackend = startMarkerBackend("ALB");
        NetServer eksBackend = startMarkerBackend("EKS", SECONDARY_LOOPBACK);
        try {
            int[] ports = FreePorts.anyInterfacePorts(2);
            int awsHttpsPort = ports[1];
            proxy = new TlsProxyServer(vertx, configWith(true, ports[0], awsHttpsPort), "127.0.0.1",
                    4510, httpsBackend.actualPort(), new ProxyPeerAddresses());
            proxy.routeServerNames(port -> true, (port, name, allowAliases) -> "alb.example.test".equals(name)
                    ? new ServerNameTarget(albBackend.actualPort(), "listener") : null);
            proxy.routeServerNames(port -> port == awsHttpsPort, (port, name, allowAliases) ->
                    "api.gr7.us-east-1.eks.example.test".equals(name)
                            ? new ServerNameTarget(SECONDARY_LOOPBACK, eksBackend.actualPort(), "cluster") : null);

            assertEquals("ALB", roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello("alb.example.test").getBytes()));
            assertEquals("EKS", roundTrip(awsHttpsPort,
                    TlsClientHelloTest.clientHello("api.gr7.us-east-1.eks.example.test").getBytes()));
            assertEquals("TLS", roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello("other.example.test").getBytes()));
        } finally {
            closeBackend(albBackend);
            closeBackend(eksBackend);
        }
    }

    /**
     * Name routing counts as live only once the AWS-HTTPS port is bound: a bind that fails, as port 443's does for an
     * unprivileged Floci, never does, however early it is asked.
     */
    @Test
    @Timeout(20)
    void awsHttpsPort_routesNamesOnlyOnceItsBindSucceeded() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        int[] ports = FreePorts.anyInterfacePorts(2);
        try (ServerSocket taken = new ServerSocket(ports[1], 50,
                InetAddress.getByName("127.0.0.1"))) {
            proxy = new TlsProxyServer(vertx, configWith(true, ports[0], ports[1]), "127.0.0.1",
                    4510, httpsBackend.actualPort(), new ProxyPeerAddresses());
            assertFalse(proxy.routesServerNamesOnAwsHttpsPort(0), "pending or failed, not live");
            assertFalse(proxy.routesServerNamesOnAwsHttpsPort(5_000));
        }
        proxy.stop();
        int[] free = FreePorts.anyInterfacePorts(2);
        proxy = new TlsProxyServer(vertx, configWith(true, free[0], free[1]), "127.0.0.1",
                4510, httpsBackend.actualPort(), new ProxyPeerAddresses());
        assertTrue(proxy.routesServerNamesOnAwsHttpsPort(5_000));
    }

    /**
     * A route for names a resource owns outright (an EKS endpoint's) is asked first, even when a load balancer route
     * that would claim the same name as an alias was added before it.
     */
    @Test
    @Timeout(20)
    void awsHttpsPort_anOwnedNameWinsOverAnAliasAddedBefore() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        NetServer albBackend = startMarkerBackend("ALB");
        NetServer eksBackend = startMarkerBackend("EKS");
        try {
            int[] ports = FreePorts.anyInterfacePorts(2);
            int awsHttpsPort = ports[1];
            proxy = new TlsProxyServer(vertx, configWith(true, ports[0], awsHttpsPort), "127.0.0.1",
                    4510, httpsBackend.actualPort(), new ProxyPeerAddresses());
            proxy.routeServerNames(port -> true, (port, name, allowAliases) -> name.endsWith(".example.test")
                    ? new ServerNameTarget(albBackend.actualPort(), "listener") : null);
            proxy.routeOwnedServerNames(port -> true, (port, name, allowAliases) ->
                    "api.gr7.us-east-1.eks.example.test".equals(name)
                            ? new ServerNameTarget(eksBackend.actualPort(), "cluster") : null);

            assertEquals("EKS", roundTrip(awsHttpsPort,
                    TlsClientHelloTest.clientHello("api.gr7.us-east-1.eks.example.test").getBytes()));
            assertEquals("ALB", roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello("alb.example.test").getBytes()));
        } finally {
            closeBackend(albBackend);
            closeBackend(eksBackend);
        }
    }

    /** A route for names a resource owns is not asked for the emulator's own names, as the only route too. */
    @Test
    @Timeout(20)
    void awsHttpsPort_anOwnedRouteIsNeverAskedForTheEmulatorsOwnNames() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        NetServer eksBackend = startMarkerBackend("EKS");
        try {
            int[] ports = FreePorts.anyInterfacePorts(2);
            int awsHttpsPort = ports[1];
            proxy = new TlsProxyServer(vertx, configWith(true, ports[0], awsHttpsPort), "127.0.0.1",
                    4510, httpsBackend.actualPort(), new ProxyPeerAddresses());
            proxy.routeOwnedServerNames(port -> true, (port, name, allowAliases) ->
                    new ServerNameTarget(eksBackend.actualPort(), "cluster"));

            assertEquals("EKS", roundTrip(awsHttpsPort,
                    TlsClientHelloTest.clientHello("api.gr7.us-east-1.eks.example.test").getBytes()));
            for (String endpoint : Set.of("localhost.floci.io", "localhost")) {
                assertEquals("TLS", roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello(endpoint).getBytes()),
                        endpoint);
            }
        } finally {
            closeBackend(eksBackend);
        }
    }

    /** A route reads the client's address, and closes a connection it refuses rather than leave it to Floci. */
    @Test
    @Timeout(20)
    void awsHttpsPort_aRouteRefusingTheClientClosesItsConnection() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        int[] ports = FreePorts.anyInterfacePorts(2);
        int awsHttpsPort = ports[1];
        List<String> clients = new CopyOnWriteArrayList<>();
        proxy = new TlsProxyServer(vertx, configWith(true, ports[0], awsHttpsPort), "127.0.0.1",
                4510, httpsBackend.actualPort(), new ProxyPeerAddresses());
        proxy.routeServerNames(port -> true, new TlsProxyServer.ServerNameRoute() {
            @Override
            public ServerNameTarget resolve(int port, String name, boolean allowAliases) {
                return fail("the proxy passes the client's address");
            }

            @Override
            public ServerNameTarget resolve(int port, String name, boolean allowAliases, String client) {
                clients.add(client);
                return "api.gr7.us-east-1.eks.example.test".equals(name) ? ServerNameTarget.REFUSED : null;
            }
        });

        awaitListening(awsHttpsPort);
        try (Socket sock = new Socket("127.0.0.1", awsHttpsPort)) {
            sock.setSoTimeout(5000);
            sock.getOutputStream().write(TlsClientHelloTest.clientHello("api.gr7.us-east-1.eks.example.test").getBytes());
            sock.getOutputStream().flush();
            assertEquals(-1, sock.getInputStream().read(), "a refused client's connection is closed");
        }
        assertEquals("TLS", roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello("other.example.test").getBytes()));
        assertEquals(List.of("127.0.0.1", "127.0.0.1"), clients);
    }

    @Test
    @Timeout(20)
    void awsHttpsPort_waitsForAClientHelloSplitAcrossWrites() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        NetServer albBackend = startMarkerBackend("ALB");
        try {
            int[] ports = FreePorts.anyInterfacePorts(2);
            int awsHttpsPort = ports[1];
            ManualDeadline deadline = new ManualDeadline();
            proxy = new TlsProxyServer(vertx, configWith(true, ports[0], awsHttpsPort), "127.0.0.1",
                    4510, httpsBackend.actualPort(), deadline, new ProxyPeerAddresses());
            proxy.routeServerNames(port -> true, (port, name, allowAliases) -> "alb.example.test".equals(name)
                    ? new ServerNameTarget(albBackend.actualPort(), "listener") : null);
            byte[] hello = TlsClientHelloTest.clientHello("alb.example.test").getBytes();

            awaitListening(awsHttpsPort);
            try (Socket sock = new Socket("127.0.0.1", awsHttpsPort)) {
                sock.setTcpNoDelay(true);
                sock.setSoTimeout(5000);
                sock.getOutputStream().write(hello, 0, 3);
                sock.getOutputStream().flush();
                // Armed means the proxy has read the partial record and is waiting for the rest.
                deadline.awaitArmed();
                sock.getOutputStream().write(hello, 3, hello.length - 3);
                sock.getOutputStream().flush();
                assertEquals("ALB", readMarker(sock.getInputStream()));
            }
        } finally {
            closeBackend(albBackend);
        }
    }

    @Test
    @Timeout(20)
    void awsHttpsPort_aRouteThatThrowsLeavesTheConnectionWithFloci() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        int[] ports = FreePorts.anyInterfacePorts(2);
        proxy = new TlsProxyServer(vertx, configWith(true, ports[0], ports[1]), "127.0.0.1",
                4510, httpsBackend.actualPort(), new ProxyPeerAddresses());
        proxy.routeServerNames(port -> true, (port, name, allowAliases) -> {
            throw new IllegalStateException("route failed");
        });

        assertEquals("TLS", roundTrip(ports[1], TlsClientHelloTest.clientHello("alb.example.test").getBytes()));
    }

    @Test
    @Timeout(20)
    void awsHttpsPort_aStalledPartialClientHelloGoesToFlociAtItsDeadline() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        int[] ports = FreePorts.anyInterfacePorts(2);
        ManualDeadline deadline = new ManualDeadline();
        proxy = new TlsProxyServer(vertx, configWith(true, ports[0], ports[1]), "127.0.0.1",
                4510, httpsBackend.actualPort(), deadline, new ProxyPeerAddresses());
        proxy.routeServerNames(port -> true,
                (port, name, allowAliases) -> fail("a partial ClientHello has no server name to route"));
        byte[] hello = TlsClientHelloTest.clientHello("alb.example.test").getBytes();

        awaitListening(ports[1]);
        try (Socket sock = new Socket("127.0.0.1", ports[1])) {
            sock.setSoTimeout(5000);
            sock.getOutputStream().write(hello, 0, 3);
            sock.getOutputStream().flush();
            deadline.awaitArmed().run();
            assertEquals("TLS", readMarker(sock.getInputStream()));
        }
    }

    @Test
    @Timeout(20)
    void awsHttpsPort_bytesTrickledAfterTheFirstNeverPushTheDeadlineBack() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        int[] ports = FreePorts.anyInterfacePorts(2);
        ManualDeadline deadline = new ManualDeadline();
        proxy = new TlsProxyServer(vertx, configWith(true, ports[0], ports[1]), "127.0.0.1",
                4510, httpsBackend.actualPort(), deadline, new ProxyPeerAddresses());
        proxy.routeServerNames(port -> true,
                (port, name, allowAliases) -> fail("the deadline passed before the ClientHello was complete"));
        byte[] hello = TlsClientHelloTest.clientHello("alb.example.test").getBytes();

        awaitListening(ports[1]);
        try (Socket sock = new Socket("127.0.0.1", ports[1])) {
            sock.setTcpNoDelay(true);
            sock.setSoTimeout(5000);
            sock.getOutputStream().write(hello[0]);
            sock.getOutputStream().flush();
            Runnable expire = deadline.awaitArmed();
            for (int i = 1; i < hello.length - 1; i++) {
                sock.getOutputStream().write(hello[i]);
                sock.getOutputStream().flush();
            }
            // The deadline armed by the first byte still fires: the later ones neither cancel nor re-arm it.
            expire.run();
            assertEquals("TLS", readMarker(sock.getInputStream()));
        }
        assertEquals(1, deadline.armCount());
    }

    @Test
    @Timeout(20)
    void awsHttpsPort_withNoListenerClaimingNamesTheFirstBytesGoStraightToFloci() throws Exception {
        httpsBackend = startMarkerBackend("TLS");
        int[] ports = FreePorts.anyInterfacePorts(2);
        ManualDeadline deadline = new ManualDeadline();
        proxy = new TlsProxyServer(vertx, configWith(true, ports[0], ports[1]), "127.0.0.1",
                4510, httpsBackend.actualPort(), deadline, new ProxyPeerAddresses());
        proxy.routeServerNames(port -> false,
                (port, name, allowAliases) -> fail("no listener claims server names on this port"));
        byte[] hello = TlsClientHelloTest.clientHello("alb.example.test").getBytes();

        awaitListening(ports[1]);
        try (Socket sock = new Socket("127.0.0.1", ports[1])) {
            sock.setSoTimeout(5000);
            sock.getOutputStream().write(hello, 0, 3);
            sock.getOutputStream().flush();
            assertEquals("TLS", readMarker(sock.getInputStream()));
        }
        assertEquals(0, deadline.armCount(), "a port no listener claims names on never waits for a whole ClientHello");
    }

    @Test
    @Timeout(20)
    void tlsDisabled_bindsNothing() throws Exception {
        int publicPort = FreePorts.anyInterfacePort();
        Vertx untouched = mock(Vertx.class);
        proxy = new TlsProxyServer(untouched, configWith(false, publicPort, 443), "127.0.0.1", 4510, 4511);
        verifyNoInteractions(untouched);
        assertFalse(portAccepts(publicPort), "no proxy should listen when TLS is disabled");
        URI direct = URI.create("http://127.0.0.1:4510/");
        assertEquals(direct, proxy.localApiEndpoint(direct), "without TLS, in-process calls keep the direct listener");
    }

    /**
     * With TLS on, an in-process API call enters the proxy's bound public port, on a loopback address of the bind
     * host's family when the bind host is a wildcard, and reaches the plain HTTP backend through it.
     */
    @ParameterizedTest
    @CsvSource({
            "127.0.0.1,127.0.0.1", "0.0.0.0,127.0.0.1",
            "::1,::1", "::,::1", "0:0:0:0:0:0:0:0,::1"
    })
    @Timeout(20)
    void localEndpointUsesTheBoundPublicPort(String bindHost, String expectedHost) throws Exception {
        EmulatorConfig config = configWith(true, 0, 0);
        when(config.security().allowUnsafeNetworkExposure()).thenReturn(true);
        httpBackend = startMarkerBackend("PLAIN");
        proxy = new TlsProxyServer(vertx, config, bindHost, httpBackend.actualPort(), 4511, new ProxyPeerAddresses());

        URI endpoint = proxy.localApiEndpoint(URI.create("http://127.0.0.1:" + httpBackend.actualPort() + "/"));

        assertEquals("http", endpoint.getScheme());
        assertEquals(InetAddress.getByName(expectedHost), InetAddress.getByName(endpoint.getHost()));
        assertTrue(endpoint.getPort() > 0);
        try (Socket socket = new Socket(endpoint.getHost(), endpoint.getPort())) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write('G');
            assertEquals("PLAIN", new String(socket.getInputStream().readNBytes(5), StandardCharsets.UTF_8));
        }
        URI elsewhere = URI.create("http://127.0.0.1:4512/");
        assertEquals(elsewhere, proxy.localApiEndpoint(elsewhere), "a listener without the proxy is called directly");
    }

    // ---- helpers ----

    /** Records the ClientHello deadline the proxy arms, and fires it on the connection's own context on request. */
    private static final class ManualDeadline implements TlsProxyServer.ClientHelloDeadline {
        private final CompletableFuture<Runnable> firstArmed = new CompletableFuture<>();
        private final AtomicInteger arms = new AtomicInteger();
        private final Set<Long> cancelled = ConcurrentHashMap.newKeySet();

        @Override
        public long arm(Runnable expired) {
            long id = arms.incrementAndGet();
            Context context = Vertx.currentContext();
            firstArmed.complete(() -> context.runOnContext(ignored -> {
                if (!cancelled.contains(id)) {
                    expired.run();
                }
            }));
            return id;
        }

        @Override
        public void cancel(long id) {
            cancelled.add(id);
        }

        /** Waits until the proxy arms its first deadline and returns what fires it. */
        Runnable awaitArmed() throws Exception {
            return firstArmed.get(5, TimeUnit.SECONDS);
        }

        int armCount() {
            return arms.get();
        }
    }

    /** The Docker host override is a name Floci serves, read from either key, the Docker key first. */
    @Test
    @Timeout(30)
    void awsHttpsPort_servesTheDockerHostOverrideFromEitherKey() throws Exception {
        assertEquals(Set.of("docker.override.test"), overridesFlociServes("docker.override.test", null));
        assertEquals(Set.of("lambda.override.test"), overridesFlociServes(null, "lambda.override.test"));
        assertEquals(Set.of("docker.override.test"),
                overridesFlociServes("docker.override.test", "lambda.override.test"));
    }

    private Set<String> overridesFlociServes(String dockerHostOverride, String lambdaDockerHostOverride)
            throws Exception {
        httpBackend = startMarkerBackend("PLAIN");
        httpsBackend = startMarkerBackend("TLS");
        NetServer albBackend = startMarkerBackend("ALB");
        try {
            int[] ports = FreePorts.anyInterfacePorts(2);
            int awsHttpsPort = ports[1];
            EmulatorConfig config = configWith(true, ports[0], awsHttpsPort);
            // The legacy Lambda key reaches docker.host-override through the config interceptor, the Docker key
            // winning when both are set.
            when(config.docker().hostOverride()).thenReturn(
                    Optional.ofNullable(dockerHostOverride != null ? dockerHostOverride : lambdaDockerHostOverride));
            proxy = new TlsProxyServer(vertx, config, "127.0.0.1",
                    httpBackend.actualPort(), httpsBackend.actualPort(), new ProxyPeerAddresses());
            proxy.routeServerNames(port -> true, (port, name, allowAliases) -> port == awsHttpsPort
                    ? new ServerNameTarget(albBackend.actualPort(), "listener") : null);

            Set<String> served = new HashSet<>();
            for (String name : List.of("docker.override.test", "lambda.override.test")) {
                String marker = roundTrip(awsHttpsPort, TlsClientHelloTest.clientHello(name).getBytes());
                String ownedName = dockerHostOverride != null ? dockerHostOverride : lambdaDockerHostOverride;
                assertEquals(name.equals(ownedName) ? "TLS" : "ALB", marker, "marker for " + name);
                if ("TLS".equals(marker)) {
                    served.add(name);
                }
            }
            return served;
        } finally {
            proxy.stop();
            proxy = null;
            closeBackend(albBackend);
            closeBackend(httpBackend);
            closeBackend(httpsBackend);
            httpBackend = null;
            httpsBackend = null;
        }
    }

    private NetServer startMarkerBackend(String marker) throws Exception {
        return startMarkerBackend(marker, "127.0.0.1");
    }

    private NetServer startMarkerBackend(String marker, String host) throws Exception {
        return startMarkerBackend(vertx, marker, host);
    }

    private static NetServer startMarkerBackend(Vertx vertx, String marker, String host) throws Exception {
        NetServer server = vertx.createNetServer();
        server.connectHandler(sock -> sock.write(marker + "\n"));
        CompletableFuture<Void> started = new CompletableFuture<>();
        server.listen(0, host).onComplete(ar -> {
            if (ar.succeeded()) {
                started.complete(null);
            } else {
                started.completeExceptionally(ar.cause());
            }
        });
        started.get(5, TimeUnit.SECONDS);
        return server;
    }

    private String roundTrip(int proxyPort, byte firstByte) throws Exception {
        return roundTrip(proxyPort, new byte[]{firstByte});
    }

    private String roundTrip(int proxyPort, byte[] firstBytes) throws Exception {
        awaitListening(proxyPort);
        try (Socket sock = new Socket("127.0.0.1", proxyPort)) {
            sock.setSoTimeout(5000);
            sock.getOutputStream().write(firstBytes);
            sock.getOutputStream().flush();
            return readMarker(sock.getInputStream());
        }
    }

    private static boolean answersPlainly(int port) throws IOException {
        try (Socket sock = new Socket("127.0.0.1", port)) {
            sock.setSoTimeout(300);
            sock.getOutputStream().write('G');
            sock.getOutputStream().flush();
            return "PLAIN".equals(readMarker(sock.getInputStream()));
        } catch (SocketTimeoutException e) {
            return false;
        }
    }

    @Test
    void markerRepliesCanArriveInFragments() throws Exception {
        try (InputStream fragments = new ByteArrayInputStream("TLS\n".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public synchronized int read(byte[] buffer, int offset, int length) {
                return super.read(buffer, offset, Math.min(length, 1));
            }
        }) {
            assertEquals("TLS", readMarker(fragments));
        }
    }

    /** Reads one complete fixture marker; the caller owns the stream. */
    private static String readMarker(InputStream input) throws IOException {
        String marker = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8)).readLine();
        assertTrue(marker != null && !marker.isEmpty(), "expected a framed marker response from the backend");
        return marker;
    }

    private void awaitListening(int port) {
        await().pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10)).atMost(Duration.ofSeconds(10))
                .until(() -> portAccepts(port));
    }

    private boolean portAccepts(int port) {
        try (Socket s = new Socket("127.0.0.1", port)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean accepts(InetAddress address, int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(address, port), 1000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static InetAddress nonLoopbackIpv4() throws SocketException {
        for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!nic.isUp() || nic.isLoopback()) {
                continue;
            }
            for (InetAddress address : Collections.list(nic.getInetAddresses())) {
                if (address instanceof Inet4Address) {
                    return address;
                }
            }
        }
        return null;
    }

    private static void closeBackend(NetServer server) {
        if (server != null) {
            server.close();
        }
    }
}
