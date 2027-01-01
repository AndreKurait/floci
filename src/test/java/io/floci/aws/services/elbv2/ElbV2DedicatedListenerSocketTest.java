package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.config.TlsProxyServer;
import io.floci.aws.config.TlsProxyServer.PinnedRoute;
import io.floci.aws.config.TlsProxyServer.ServerNameRoute;
import io.floci.aws.config.TlsProxyServer.ServerNameTarget;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.CertificateReferenceResolver.CertificateMaterial;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.docker.BridgeGatewayRelay;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.MutualAuthentication;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.services.elbv2.model.TrustStore;
import io.floci.aws.testing.ClientAnswers;
import io.floci.aws.testing.ClientCertificates;
import io.floci.aws.testing.LastBytes;
import io.floci.aws.testing.NamedVpcs;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.RecordingVpcAdmission;
import io.floci.aws.testing.TlsTrust;
import io.floci.aws.testutil.FreePorts;
import io.floci.aws.testutil.RefusingListenerAddresses;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.Http2Settings;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.http.StreamResetException;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.PemKeyCertOptions;
import io.vertx.core.net.SocketAddress;
import io.vertx.core.parsetools.RecordParser;
import io.vertx.ext.web.Router;
import org.bouncycastle.asn1.x500.X500Name;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.CertificateExpiredException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.publishRuntime;
import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.removeRuntime;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A listener's own socket, which its load balancer's node relays forward to: it serves that listener alone, whatever
 * other listeners share its port on Floci's address.
 */
@ResourceLock(ParallelLocks.PORTS)
class ElbV2DedicatedListenerSocketTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final byte TLS_HANDSHAKE_RECORD = 0x16;
    private static final String QUOTAS_HOST = "quotas.example.test";
    private static final String CUT_HOST = "cut.example.test";
    private static final String VERIFY_HOST = "verify.example.test";
    private static final String GRPC_HOST = "grpc.example.test";
    private static final String TRUST_ARN = "arn:aws:elasticloadbalancing:us-east-1:" + ACCOUNT + ":truststore/verify/1";

    private Vertx vertx;
    private ElbV2DataPlane plane;
    private ProxyPeerAddresses peerAddresses;
    private int sharedPort;

    @BeforeEach
    void setUp() throws IOException {
        vertx = Vertx.vertx();
        peerAddresses = spy(new ProxyPeerAddresses());
        plane = new ElbV2DataPlane(peerAddresses);
        plane.vertx = vertx;
        plane.config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(plane.config.services().elbv2().mock()).thenReturn(false);
        when(plane.config.services().elbv2().backendKeepAliveTimeoutSeconds()).thenReturn(60);
        when(plane.config.port()).thenReturn(4566);
        plane.tlsProxyServer = mock(TlsProxyServer.class);
        when(plane.tlsProxyServer.reservesPort(anyInt())).thenReturn(false);
        plane.elbV2Service = mock(ElbV2Service.class);
        plane.healthChecker = mock(ElbV2HealthChecker.class);
        plane.certificateResolver = mock(CertificateReferenceResolver.class);
        plane.drains = new ElbV2TargetDrains(vertx);
        plane.init();
        sharedPort = FreePorts.anyInterfacePort();
    }

    @AfterEach
    void tearDown() throws Exception {
        plane.shutdown();
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "TCP"})
    void aDedicatedSocketDoesNotListenOnOtherLocalAddresses(String protocol) throws Exception {
        when(plane.elbV2Service.dedicatedListenerHost()).thenReturn("127.0.0.1");
        Listener selected = listener("private", protocol);
        Rule rule = "TCP".equals(protocol)
                ? forward(selected, targetGroup("private", target("private"))) : fixedResponse(selected, "private");
        publishRuntime(plane, selected, REGION, null, List.of(rule));
        int port = plane.dedicatedPort(selected.getListenerArn(), candidate -> false);

        if ("TCP".equals(protocol)) {
            assertEquals("private", readGreeting(port));
        } else {
            assertTrue(httpGet(port, "unrelated.example").endsWith("private"));
        }
        assertThrows(IOException.class, () -> {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.2", port), 1000);
            }
        });
    }

    /**
     * The relays' address is on the bridge side: a connection its admission refuses, as one there from no Docker
     * network, is closed unanswered. 127.0.0.2 stands for the Docker bridge gateway.
     */
    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "TCP"})
    void aDedicatedSocketClosesAConnectionItsAdmissionRefuses(String protocol) throws Exception {
        when(plane.elbV2Service.dedicatedListenerHost()).thenReturn(RefusingListenerAddresses.BRIDGE);
        plane.listenerAddresses = new RefusingListenerAddresses();
        Listener selected = listener("guarded", protocol);
        Rule rule = "TCP".equals(protocol)
                ? forward(selected, targetGroup("guarded", target("guarded"))) : fixedResponse(selected, "guarded");
        publishRuntime(plane, selected, REGION, null, List.of(rule));
        int port = plane.dedicatedPort(selected.getListenerArn(), candidate -> false);

        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(RefusingListenerAddresses.BRIDGE, port), 5000);
            socket.setSoTimeout(5000);
            String answer;
            try {
                socket.getOutputStream().write(("GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                answer = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException closed) {
                answer = "";
            }
            assertEquals("", answer, "the refused connection is closed unanswered");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "TCP"})
    void retiringTheNodePathClosesItsSocketWhileKeepingTheListenerDefinition(String protocol) throws Exception {
        Listener selected = listener("retired", protocol);
        Rule rule = "TCP".equals(protocol)
                ? forward(selected, targetGroup("retired", target("ready"))) : fixedResponse(selected, "ready");
        publishRuntime(plane, selected, REGION, null, List.of(rule));
        int port = plane.dedicatedPort(selected.getListenerArn(), candidate -> false);

        plane.closeDedicatedSocketsForLoadBalancer(selected.getLoadBalancerArn());

        assertRefused(port);
        assertTrue(plane.dedicatedPort(selected.getListenerArn(), candidate -> false) > 0,
                "Retiring a node transport must not delete the configured listener");
    }

    @Test
    void anHttpListenersOwnSocketServesItWhateverTheHostHeader() throws Exception {
        Listener a = listener("a", "HTTP");
        Listener b = listener("b", "HTTP");
        publishRuntime(plane, a, REGION, null, List.of(fixedResponse(a, "from a")));
        publishRuntime(plane, b, REGION, null, List.of(fixedResponse(b, "from b")));

        int portA = plane.dedicatedPort(a.getListenerArn(), port -> false);
        int portB = plane.dedicatedPort(b.getListenerArn(), port -> false);

        assertNotEquals(portA, portB);
        assertTrue(httpGet(portA, "unrelated.example").endsWith("from a"));
        assertTrue(httpGet(portB, "unrelated.example").endsWith("from b"));
        assertEquals(portA, plane.dedicatedPort(a.getListenerArn(), port -> false));
    }

    @Test
    void aTcpListenerParkedOnTheSharedPortIsRelayedThroughItsOwnSocket() throws Exception {
        Listener a = listener("a", "TCP");
        Listener b = listener("b", "TCP");
        publishRuntime(plane, a, REGION, null, List.of(forward(a, targetGroup("tg-a", target("A")))));
        publishRuntime(plane, b, REGION, null, List.of(forward(b, targetGroup("tg-b", target("B")))));

        assertEquals("A", readGreeting(plane.dedicatedPort(a.getListenerArn(), port -> false)));
        assertEquals("B", readGreeting(plane.dedicatedPort(b.getListenerArn(), port -> false)));
    }

    @Test
    void tlsNodesSharingACertificateAndPortForwardToTheirOwnTcpGroups() throws Exception {
        when(plane.elbV2Service.hasNetworkNodes(eq(REGION), anyString())).thenReturn(true);
        String host = "router.example.test";
        CertificateGenerator.GeneratedCertificate pair = certificate(host);
        CertificateMaterial shared = material("shared", pair);
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION), eq(shared.arn())))
                .thenReturn(shared);
        KeyStore roots = KeyStore.getInstance(KeyStore.getDefaultType());
        roots.load(null, null);
        roots.setCertificateEntry("listener", Pem.parseCertificate(pair.certificatePem()));
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(roots);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, trust.getTrustManagers(), null);

        Listener first = listener("first", "TLS");
        Listener second = listener("second", "TLS");
        for (Listener listener : List.of(first, second)) {
            listener.setDefaultCertificate(shared.arn());
            String name = listener == first ? "first" : "second";
            TargetGroup group = targetGroup(name, target(name));
            TargetDescription healthy = group.getTargets().getFirst();
            when(plane.healthChecker.isHealthy(group.getTargetGroupArn(), healthy, healthy.getPort())).thenReturn(true);
            TargetDescription unhealthy = new TargetDescription();
            unhealthy.setId("127.0.0.1");
            unhealthy.setPort(target("unhealthy"));
            group.setTargets(List.of(unhealthy, healthy));
            publishRuntime(plane, listener, REGION, null, List.of(forward(listener, group)));
        }

        Listener application = listener("web", "HTTPS");
        application.setDefaultCertificate(shared.arn());
        publishRuntime(plane, application, REGION, null, List.of(fixedResponse(application, "web")));

        for (Listener listener : List.of(first, second, application)) {
            int port = plane.dedicatedPort(listener.getListenerArn(), candidate -> false);
            assertTrue(port > 0);
            try (Socket raw = new Socket(InetAddress.getLoopbackAddress(), port);
                 SSLSocket socket = (SSLSocket) tls.getSocketFactory().createSocket(raw, host, port, true)) {
                SSLParameters parameters = socket.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                socket.setSSLParameters(parameters);
                socket.setSoTimeout(5000);
                socket.startHandshake();
                if (listener == application) {
                    socket.getOutputStream().write(("GET / HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    assertTrue(new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8).endsWith("web"));
                } else {
                    assertEquals(listener == first ? "first" : "second",
                            new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                }
            }
        }
    }

    @Test
    void tlsSocketsKeepTheirOwnTargetsWhenASharedTcpListenerLeaves() throws Exception {
        String host = "stream.example.test";
        CertificateMaterial cert = material("stream", certificate(host));
        SSLContext trust = TlsTrust.trusting(Pem.parseCertificate(cert.certificateBody()));
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION), eq(cert.arn()))).thenReturn(cert);
        Listener shared = listener("shared", "TCP");
        publishRuntime(plane, shared, REGION, null, List.of(forward(shared, targetGroup("plain", target("plain")))));
        List<Listener> nodes = List.of(listener("alpha", "TLS"), listener("beta", "TLS"));
        for (int i = 0; i < nodes.size(); i++) {
            Listener node = nodes.get(i);
            when(plane.elbV2Service.hasNetworkNodes(REGION, node.getLoadBalancerArn())).thenReturn(true);
            node.setDefaultCertificate(cert.arn());
            String greeting = node.getLoadBalancerArn();
            TargetGroup group = targetGroup("stream-" + i, target(greeting));
            publishRuntime(plane, node, REGION, null, List.of(forward(node, group)));
        }
        await().untilAsserted(() -> assertEquals("plain", readGreeting(sharedPort)));
        removeRuntime(plane, shared.getListenerArn(), sharedPort);
        assertRefused(sharedPort);
        for (Listener node : nodes) {
            int port = plane.dedicatedPort(node.getListenerArn(), candidate -> false);
            try (SSLSocket socket = ElbV2TlsReadiness.openTlsConnection(trust, host, port, 5000, "HTTPS")) {
                assertEquals(node.getLoadBalancerArn(),
                        new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            }
        }
    }

    @Test
    void aTlsListenerReachesATlsTargetWhoseCertificateIsNotValid() throws Exception {
        CertificateGenerator generator = new CertificateGenerator();
        KeyPair keys = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        X500Name name = new X500Name("CN=other.example.test");
        X509Certificate expired = generator.signCertificate(name, keys.getPublic(), name, keys.getPrivate(),
                List.of("other.example.test"), false, CertificateGenerator.LeafUsage.SERVER, -1);
        assertThrows(CertificateExpiredException.class, expired::checkValidity);
        NetServerOptions options = ElbV2TlsTargets.serving(new NetServerOptions(),
                generator.toPem(expired), generator.toPem(keys.getPrivate()));
        int targetPort = listen(options, socket ->
                socket.handler(RecordParser.newFixed(4, bytes -> socket.end(Buffer.buffer("echo ").appendBuffer(bytes)))));

        try (SSLSocket client = connectThroughTlsListener(targetPort)) {
            client.getOutputStream().write("ping".getBytes(StandardCharsets.UTF_8));
            assertEquals("echo ping", new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void aTlsTargetThatSpeaksFirstLosesNothing() throws Exception {
        String greeting = "0123456789abcdef".repeat(16 * 1024);
        int targetPort = listen(tlsTarget(),
                socket -> socket.end(Buffer.buffer(greeting)));

        try (SSLSocket client = connectThroughTlsListener(targetPort)) {
            assertEquals(greeting, new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void aFailedTargetHandshakeClosesTheClientAndNeverFallsBackToPlaintext() throws Exception {
        List<Buffer> connections = new CopyOnWriteArrayList<>();
        int targetPort = listen(new NetServerOptions(), socket -> {
            Buffer received = Buffer.buffer();
            connections.add(received);
            socket.handler(bytes -> {
                received.appendBuffer(bytes);
                socket.write("not a TLS server");
            });
        });

        try (SSLSocket client = connectThroughTlsListener(targetPort)) {
            client.getOutputStream().write("payload".getBytes(StandardCharsets.UTF_8));
            assertEquals(-1, client.getInputStream().read());
        } catch (SocketException reset) {
            // Closing a socket that still holds the unread payload may reset it: the client is closed all the same.
            assertFalse(reset instanceof ConnectException, reset::toString);
        }

        assertEquals(1, connections.size());
        Buffer received = connections.getFirst();
        assertEquals(TLS_HANDSHAKE_RECORD, received.getByte(0));
        assertFalse(received.toString(StandardCharsets.ISO_8859_1).contains("payload"));
    }

    @Test
    void aClientThatLeavesClosesItsTlsTargetConnection() throws Exception {
        CompletableFuture<Void> targetClosed = new CompletableFuture<>();
        int targetPort = listen(tlsTarget(), socket -> {
            socket.closeHandler(targetClosed::complete);
            socket.write("ready");
        });

        try (SSLSocket client = connectThroughTlsListener(targetPort)) {
            assertEquals("ready", new String(client.getInputStream().readNBytes(5), StandardCharsets.UTF_8));
        }

        targetClosed.get(10, TimeUnit.SECONDS);
    }

    @Test
    void anHttpsListenersOwnSocketServesItsCertificateAndTheNextOneItIsGiven() throws Exception {
        CertificateGenerator.GeneratedCertificate first = certificate("first.example.test");
        CertificateGenerator.GeneratedCertificate second = certificate("second.example.test");
        Listener a = listener("a", "HTTPS");
        a.setDefaultCertificate("arn:aws:acm:us-east-1:000000000000:certificate/first");
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION),
                eq("arn:aws:acm:us-east-1:000000000000:certificate/first")))
                .thenReturn(material("first", first));
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION),
                eq("arn:aws:acm:us-east-1:000000000000:certificate/second")))
                .thenReturn(material("second", second));
        publishRuntime(plane, a, REGION, null, List.of(fixedResponse(a, "secure")));

        int port = plane.dedicatedPort(a.getListenerArn(), candidate -> false);
        assertEquals(Pem.parseCertificate(first.certificatePem()), serverCertificate(port, "first.example.test"));

        a.setDefaultCertificate("arn:aws:acm:us-east-1:000000000000:certificate/second");
        publishRuntime(plane, a, REGION, sharedPort, List.of(fixedResponse(a, "secure")));

        assertEquals(Pem.parseCertificate(second.certificatePem()), serverCertificate(port, "second.example.test"));
        assertEquals(port, plane.dedicatedPort(a.getListenerArn(), candidate -> false));
    }

    @Test
    void anHttpsListenersOwnSocketNegotiatesHttp2() throws Exception {
        String certificateArn = "arn:aws:acm:us-east-1:000000000000:certificate/first";
        Listener a = listener("a", "HTTPS");
        a.setDefaultCertificate(certificateArn);
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION), eq(certificateArn)))
                .thenReturn(material("first", certificate("first.example.test")));
        publishRuntime(plane, a, REGION, null, List.of(fixedResponse(a, "secure")));

        int port = plane.dedicatedPort(a.getListenerArn(), candidate -> false);

        try (SSLSocket socket = handshake(port, "first.example.test", "h2", "http/1.1")) {
            assertEquals("h2", socket.getApplicationProtocol());
        }
        try (SSLSocket socket = handshake(port, "first.example.test", "http/1.1")) {
            assertEquals("http/1.1", socket.getApplicationProtocol());
        }
    }

    @Test
    void aListenerThatChangesProtocolGetsANewSocketAndTheOldOneCloses() throws Exception {
        Listener a = listener("a", "HTTP");
        publishRuntime(plane, a, REGION, null, List.of(forward(a, targetGroup("tg-a", target("A")))));
        int httpPort = plane.dedicatedPort(a.getListenerArn(), port -> false);

        a.setProtocol("TCP");
        publishRuntime(plane, a, REGION, sharedPort, List.of(forward(a, targetGroup("tg-a", target("A")))));
        int tcpPort = plane.dedicatedPort(a.getListenerArn(), port -> false);

        assertNotEquals(httpPort, tcpPort);
        assertEquals("A", readGreeting(tcpPort));
        assertRefused(httpPort);
    }

    @Test
    void aDeletedListenersSocketClosesAndItHasNoneAfter() throws Exception {
        Listener a = listener("a", "HTTP");
        publishRuntime(plane, a, REGION, null, List.of(fixedResponse(a, "from a")));
        int port = plane.dedicatedPort(a.getListenerArn(), candidate -> false);

        removeRuntime(plane, a.getListenerArn(), sharedPort);

        assertRefused(port);
        assertEquals(-1, plane.dedicatedPort(a.getListenerArn(), candidate -> false));
    }

    @Test
    void aPortARelayStillForwardsToIsPassedOver() throws Exception {
        Listener a = listener("a", "HTTP");
        publishRuntime(plane, a, REGION, null, List.of(fixedResponse(a, "from a")));
        List<Integer> offered = new ArrayList<>();

        int port = plane.dedicatedPort(a.getListenerArn(), candidate -> {
            offered.add(candidate);
            return offered.size() == 1;
        });

        assertEquals(2, offered.size());
        assertNotEquals(offered.get(0), offered.get(1));
        assertEquals(offered.get(1), port);
        assertTrue(httpGet(port, "any").endsWith("from a"));
    }

    @Test
    void aResetClosesEveryListenersOwnSocket() throws Exception {
        Listener a = listener("a", "HTTP");
        publishRuntime(plane, a, REGION, null, List.of(fixedResponse(a, "from a")));
        int port = plane.dedicatedPort(a.getListenerArn(), candidate -> false);

        plane.clear();

        assertRefused(port);
    }

    @Test
    void purgingAnAccountClosesItsListenersAlone() throws Exception {
        Listener a = listener("a", "HTTP");
        publishRuntime(plane, a, REGION, null, List.of(fixedResponse(a, "from a")));
        int port = plane.dedicatedPort(a.getListenerArn(), candidate -> false);

        plane.purgeAccount("222222222222");
        assertTrue(httpGet(port, "any").endsWith("from a"));
        plane.purgeAccount(ACCOUNT);

        assertRefused(port);
        assertRefused(sharedPort);
        assertEquals(-1, plane.dedicatedPort(a.getListenerArn(), candidate -> false));
    }

    /** Turning HTTP/2 off or on for a load balancer keeps its listener's own socket: each handshake reads the setting. */
    @Test
    void anHttpsListenersOwnSocketOffersHttp2OnlyWhileItsLoadBalancerTakesIt() throws Exception {
        Listener a = listener("h2", "HTTPS");
        a.setDefaultCertificate("arn:aws:acm:us-east-1:000000000000:certificate/h2");
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION), eq(a.getDefaultCertificate())))
                .thenReturn(material("h2", certificate("h2.example.test")));
        publishRuntime(plane, a, REGION, null, List.of(fixedResponse(a, "secure")));
        int port = plane.dedicatedPort(a.getListenerArn(), candidate -> false);

        for (String enabled : List.of("false", "true")) {
            plane.elbV2Service.getLoadBalancer(REGION, a.getLoadBalancerArn()).getAttributes()
                    .put("routing.http2.enabled", enabled);
            try (SSLSocket socket = handshake(port, "h2.example.test", "h2", "http/1.1")) {
                assertEquals("true".equals(enabled) ? "h2" : "http/1.1", socket.getApplicationProtocol());
            }
        }
        assertEquals(port, plane.dedicatedPort(a.getListenerArn(), candidate -> false));
    }

    /** Listeners of two load balancers on one port of Floci's address each get their own load balancer's HTTP/2. */
    @Test
    void aListenerThatJoinsAPortWithHttp2OffLeavesTheOthersTheirs() throws Exception {
        Listener first = listener("first", "HTTPS");
        first.setDefaultCertificate("arn:aws:acm:us-east-1:000000000000:certificate/first");
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION), eq(first.getDefaultCertificate())))
                .thenReturn(material("first", certificate("first-1.elb.localhost.floci.io")));
        publishRuntime(plane, first, REGION, null, List.of(fixedResponse(first, "first")));
        Listener second = listener("second", "HTTPS");
        second.setDefaultCertificate("arn:aws:acm:us-east-1:000000000000:certificate/second");
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION), eq(second.getDefaultCertificate())))
                .thenReturn(material("second", certificate("second-1.elb.localhost.floci.io")));
        plane.elbV2Service.getLoadBalancer(REGION, second.getLoadBalancerArn()).getAttributes()
                .put("routing.http2.enabled", "false");
        publishRuntime(plane, second, REGION, sharedPort, List.of(fixedResponse(second, "second")));
        plane.awaitPort(sharedPort);

        try (SSLSocket socket = handshake(sharedPort, "first-1.elb.localhost.floci.io", "h2", "http/1.1")) {
            assertEquals("h2", socket.getApplicationProtocol());
        }
        try (SSLSocket socket = handshake(sharedPort, "second-1.elb.localhost.floci.io", "h2", "http/1.1")) {
            assertEquals("http/1.1", socket.getApplicationProtocol());
        }
    }

    /** The HTTP/2 of a listener's own HTTPS socket takes the quotas of an ALB: 60 KB of request headers, 128 streams. */
    @Test
    void anHttp2ConnectionOnAListenersOwnSocketTakesTheQuotasOfAnAlb() throws Exception {
        CertificateGenerator.GeneratedCertificate pair = certificate(QUOTAS_HOST);
        Listener a = listener("quotas", "HTTPS");
        a.setDefaultCertificate("arn:aws:acm:us-east-1:000000000000:certificate/quotas");
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION), eq(a.getDefaultCertificate())))
                .thenReturn(material("quotas", pair));
        publishRuntime(plane, a, REGION, null, List.of(fixedResponse(a, "served")));
        int port = plane.dedicatedPort(a.getListenerArn(), candidate -> false);
        HttpClient client = http2Client(null);
        try {
            Future<String> headed = client.request(requestTo(port, QUOTAS_HOST, "/")).compose(request -> {
                for (int header = 0; header < 4; header++) {
                    request.putHeader("x-session-" + header, "s".repeat(15_000));
                }
                return answer(request);
            });
            assertEquals("200 served", awaitFuture(headed));

            HttpClientRequest probe = awaitFuture(client.request(requestTo(port, QUOTAS_HOST, "/")));
            assertEquals("200 served", answerTo(probe));
            assertEquals(128, assertInstanceOf(Http2Settings.class, probe.connection().remoteSettings())
                    .getMaxConcurrentStreams());

            List<Future<String>> inFlight = new ArrayList<>();
            for (int stream = 0; stream < 128; stream++) {
                inFlight.add(answerLater(client, port, QUOTAS_HOST, "/" + stream));
            }
            for (Future<String> answer : inFlight) {
                assertEquals("200 served", awaitFuture(answer));
            }
        } finally {
            client.close();
        }
    }

    /** One stream of an HTTP/2 connection on a listener's own socket whose target breaks its answer ends only itself. */
    @Test
    void aTargetThatBreaksOffItsAnswerEndsOnlyItsOwnStreamOnAListenersOwnSocket() throws Exception {
        int targetPort = listen(new NetServerOptions(), socket -> socket.handler(bytes -> {
            if (bytes.toString(StandardCharsets.US_ASCII).startsWith("GET /cut")) {
                socket.write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\npart")
                        .onSuccess(ignored -> socket.close());
            } else {
                socket.write("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nwhole");
            }
        }));
        CertificateGenerator.GeneratedCertificate pair = certificate(CUT_HOST);
        Listener a = listener("cut", "HTTPS");
        a.setDefaultCertificate("arn:aws:acm:us-east-1:000000000000:certificate/cut");
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION), eq(a.getDefaultCertificate())))
                .thenReturn(material("cut", pair));
        TargetGroup group = targetGroup("cut", targetPort);
        group.setProtocol("HTTP");
        publishRuntime(plane, a, REGION, null, List.of(forward(a, group)));
        int port = plane.dedicatedPort(a.getListenerArn(), candidate -> false);
        HttpClient client = http2Client(null);
        try {
            Future<String> cut = answerLater(client, port, CUT_HOST, "/cut");
            Future<String> whole = answerLater(client, port, CUT_HOST, "/whole");
            ExecutionException failure = assertThrows(ExecutionException.class, () -> awaitFuture(cut));
            assertEquals(0x2L, assertInstanceOf(StreamResetException.class, failure.getCause()).getCode());
            assertEquals("200 whole", awaitFuture(whole));
        } finally {
            client.close();
        }
    }

    /**
     * A verifying listener's own socket, over HTTP/2: a client whose certificate its trust store vouches for is answered,
     * and a client without one, or with one from another authority, is refused and reaches no rule.
     */
    @Test
    void aVerifyingListenersOwnSocketAnswersOverHttp2OnlyTheClientsItsTrustStoreVouchesFor() throws Exception {
        ClientCertificates.Identity root = ClientCertificates.root("Clients");
        TrustStore store = new TrustStore(TRUST_ARN, "verify", root.pem(), 1, List.of(), 0, "v1");
        plane.trustStores = mock(ElbV2TrustStores.class);
        when(plane.trustStores.trust(TRUST_ARN)).thenReturn(Optional.of(ElbV2ClientTrust.of(store)));
        CertificateGenerator.GeneratedCertificate pair = certificate(VERIFY_HOST);
        Listener a = listener("verify", "HTTPS");
        a.setDefaultCertificate("arn:aws:acm:us-east-1:000000000000:certificate/verify");
        a.setMutualAuthentication(new MutualAuthentication("verify", TRUST_ARN, Boolean.FALSE, null, null));
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION), eq(a.getDefaultCertificate())))
                .thenReturn(material("verify", pair));
        publishRuntime(plane, a, REGION, null, List.of(fixedResponse(a, "served")));
        int port = plane.dedicatedPort(a.getListenerArn(), candidate -> false);
        ClientCertificates.Identity admitted = ClientCertificates.client("CN=admitted", root).sign();
        ClientCertificates.Identity foreign = ClientCertificates.client("CN=foreign", ClientCertificates.root("Other"))
                .sign();
        HttpClient asAdmitted = http2Client(admitted);
        HttpClient asNone = http2Client(null);
        HttpClient asForeign = http2Client(foreign);
        try {
            assertEquals("200 served", awaitFuture(answerLater(asAdmitted, port, VERIFY_HOST, "/")));
            assertEquals("200 served", awaitFuture(answerLater(asAdmitted, port, VERIFY_HOST, "/again")));
            assertEquals("refused", answerOrRefusal(asNone, port));
            assertEquals("refused", answerOrRefusal(asForeign, port));
        } finally {
            asAdmitted.close();
            asNone.close();
            asForeign.close();
        }
    }

    /** A gRPC call on a listener's own socket: the target's status comes back in the trailers of the HTTP/2 answer. */
    @Test
    void aGrpcTargetsStatusComesBackInItsTrailersOnAListenersOwnSocket() throws Exception {
        HttpServer target = vertx.createHttpServer().requestHandler(request -> {
            request.response().putHeader("content-type", "application/grpc").setChunked(true).write("frame");
            request.response().putTrailer("grpc-status", "0");
            request.response().end();
        }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        CertificateGenerator.GeneratedCertificate pair = certificate(GRPC_HOST);
        Listener a = listener("grpc", "HTTPS");
        a.setDefaultCertificate("arn:aws:acm:us-east-1:000000000000:certificate/grpc");
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION), eq(a.getDefaultCertificate())))
                .thenReturn(material("grpc", pair));
        TargetGroup group = targetGroup("grpc", target.actualPort());
        group.setProtocol("HTTP");
        group.setProtocolVersion("GRPC");
        publishRuntime(plane, a, REGION, null, List.of(forward(a, group)));
        int port = plane.dedicatedPort(a.getListenerArn(), candidate -> false);
        HttpClient client = http2Client(null);
        try {
            assertEquals("200 header=null trailer=0 body=frame",
                    awaitFuture(grpcCall(client, port, GRPC_HOST, "/pkg.Service/Call")));
        } finally {
            client.close();
            awaitFuture(target.close());
        }
    }

    /** A gRPC call: a POST with "te: trailers", answered with its status and body. */
    private static Future<String> grpcCall(HttpClient client, int port, String host, String path) {
        return client.request(requestTo(port, host, path).setMethod(HttpMethod.POST))
                .compose(request -> {
                    request.putHeader("content-type", "application/grpc");
                    request.putHeader("te", "trailers");
                    return ClientAnswers.answer(request, "frame", response -> response.body().map(body ->
                            response.statusCode() + " header=" + response.getHeader("grpc-status")
                                    + " trailer=" + response.trailers().get("grpc-status") + " body=" + body));
                });
    }

    @Test
    void aListenerWithNoBindingHasNoSocket() {
        assertEquals(-1, plane.dedicatedPort("arn:aws:elasticloadbalancing:us-east-1:000000000000:listener/app/"
                + "none/1/2", port -> false));
    }

    // Catches: a workload in another VPC served by a load balancer's node path, whose own socket any network reaches.
    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "TCP"})
    void aDedicatedSocketIsOnlyItsLoadBalancersVpcsEvenWhenThatIsInternetFacing(String protocol) throws Exception {
        RecordingVpcAdmission admission = guard();
        Listener selected = listener("own", protocol);
        placed(selected, "internet-facing");
        publishRuntime(plane, selected, REGION, null, List.of(answering(selected)));

        assertEquals("", unanswered(plane.dedicatedPort(selected.getListenerArn(), candidate -> false)));
        assertEquals(List.of(Optional.of(PLACE)), admission.resources);
        assertEquals(List.of("127.0.0.1"), admission.peers);
    }

    // Catches: a workload in another VPC served by an internal load balancer on its port of Floci's address.
    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "TCP"})
    void aSharedPortIsOnlyItsLoadBalancersVpcsWhenThatIsInternal(String protocol) throws Exception {
        RecordingVpcAdmission admission = guard();
        Listener selected = listener("inside", protocol);
        LoadBalancer balancer = placed(selected, "internal");
        publishRuntime(plane, selected, REGION, null, List.of(answering(selected)));
        awaitListening(sharedPort);

        assertEquals("", unanswered(sharedPort));
        // The probe's own connection to a TCP listener is judged as well.
        assertEquals(Set.of(Optional.of(PLACE)), Set.copyOf(admission.resources));

        balancer.setScheme("internet-facing");
        assertTrue(unanswered(sharedPort).endsWith("answer"));
        assertEquals(Optional.empty(), admission.resources.getLast());
    }

    @Test
    void aListenerWhoseLoadBalancerIsGoneIsReachedFromNoVpc() throws Exception {
        RecordingVpcAdmission admission = guard();
        Listener selected = listener("gone", "HTTP");
        placed(selected, "internet-facing");
        publishRuntime(plane, selected, REGION, null, List.of(answering(selected)));
        awaitListening(sharedPort);
        when(plane.elbV2Service.getLoadBalancerForListener(REGION, selected.getListenerArn(),
                selected.getLoadBalancerArn())).thenReturn(null);

        assertEquals("", unanswered(sharedPort));
        assertEquals(Optional.of(VpcResource.UNKNOWN), admission.resources.getLast());
    }

    // Catches: every client of the TLS proxy or the relay taken for loopback, or one that names another in a header.
    @Test
    void theClientJudgedIsTheTransportsWhateverAHeaderSays() throws Exception {
        SocketAddress accepted = SocketAddress.inetSocketAddress(4000, "172.17.0.1");
        doReturn(accepted).when(peerAddresses).resolve(any(), any());
        plane.bridgeGatewayRelay = mock(BridgeGatewayRelay.class);
        when(plane.bridgeGatewayRelay.relaysTo(sharedPort)).thenReturn(true);
        when(plane.bridgeGatewayRelay.clientOf(accepted))
                .thenReturn(SocketAddress.inetSocketAddress(5000, "172.17.0.9"));
        RecordingVpcAdmission admission = guard();
        Listener selected = listener("inside", "HTTP");
        placed(selected, "internal");
        publishRuntime(plane, selected, REGION, null, List.of(answering(selected)));
        awaitListening(sharedPort);

        assertEquals("", unanswered(sharedPort));
        assertEquals(List.of("172.17.0.9"), admission.peers);

        when(plane.bridgeGatewayRelay.clientOf(accepted)).thenReturn(null);
        assertEquals("", unanswered(sharedPort));
        assertEquals(List.of("172.17.0.9"), admission.peers, "the relay does not tell the second one's client");

        when(plane.bridgeGatewayRelay.relaysTo(sharedPort)).thenReturn(false);
        assertEquals("", unanswered(sharedPort));
        assertEquals(List.of("172.17.0.9", "172.17.0.1"), admission.peers, "the relay does not carry the port");
    }

    // Catches: a client whose record the TLS proxy already dropped taken for the proxy itself, on this host.
    @Test
    void behindTheTlsProxyAClientItHasNoRecordOfIsRefused() throws Exception {
        when(plane.tlsProxyServer.reservesPort(sharedPort)).thenReturn(true);
        when(plane.tlsProxyServer.registerTlsRoute(anyInt(), any(), any(), any())).thenReturn(true);
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION), anyString()))
                .thenReturn(material("proxied", certificate("proxied.example.test")));
        RecordingVpcAdmission admission = guard();
        Listener selected = listener("proxied", "HTTPS");
        when(plane.tlsProxyServer.pinnedRoute(anyInt(), any()))
                .thenReturn(new PinnedRoute(selected.getListenerArn()));
        selected.setDefaultCertificate("arn:aws:acm:us-east-1:000000000000:certificate/proxied");
        placed(selected, "internal");
        publishRuntime(plane, selected, REGION, null, List.of(fixedResponse(selected, "secure")));
        int backend = await().atMost(10, TimeUnit.SECONDS).until(this::proxiedBackend, Objects::nonNull).port();

        doReturn(SocketAddress.inetSocketAddress(4000, "172.17.0.9")).when(peerAddresses).peerOf(any(), any());
        assertEquals("", secureAnswer(backend));
        assertEquals(List.of("172.17.0.9"), admission.peers);

        doReturn(null).when(peerAddresses).peerOf(any(), any());
        assertEquals("", secureAnswer(backend));
        assertEquals(List.of("172.17.0.9"), admission.peers, "nothing tells whose connection the second is");
    }

    // Catches: a container that connects through the relay named by the relay's address to the targets and in the log.
    @Test
    void aTargetSeesTheContainerBehindTheRelay() throws Exception {
        relayFor("172.17.0.9");
        relayedListener();
        awaitListening(sharedPort);

        assertTrue(httpGet(sharedPort, "relayed-1.elb.localhost.floci.io").endsWith("\r\n\r\n172.17.0.9"));

        when(plane.bridgeGatewayRelay.relaysTo(sharedPort)).thenReturn(false);
        assertTrue(httpGet(sharedPort, "relayed-1.elb.localhost.floci.io").endsWith("\r\n\r\n127.0.0.1"),
                "the relay does not carry the port");
    }

    // Catches: the same on Floci's own port, or the client that a trusted proxy's header names replaced there.
    @Test
    void onFlocisOwnPortATargetSeesTheContainerOrTheClientATrustedProxyNames() throws Exception {
        when(plane.config.services().elbv2().enabled()).thenReturn(true);
        relayFor("172.17.0.9");
        relayedListener();
        awaitListening(sharedPort);
        AtomicReference<SocketAddress> named = new AtomicReference<>();
        Router router = Router.router(vertx);
        plane.register(router);
        int port = vertx.createHttpServer().requestHandler(request -> router.handle(named.get() == null ? request
                        : ElbV2ProxyHandler.withClientAddress(request, named.get()))).listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS).actualPort();
        String host = "relayed-1.elb.localhost.floci.io:" + sharedPort;

        assertTrue(httpGet(port, host).endsWith("\r\n\r\n172.17.0.9"));

        named.set(SocketAddress.inetSocketAddress(4000, "10.0.0.5"));
        assertTrue(httpGet(port, host).endsWith("\r\n\r\n10.0.0.5"));
    }

    /** A bridge gateway relay that made every connection, for the container at {@code address}. */
    private void relayFor(String address) {
        plane.bridgeGatewayRelay = mock(BridgeGatewayRelay.class);
        when(plane.bridgeGatewayRelay.relaysTo(sharedPort)).thenReturn(true);
        when(plane.bridgeGatewayRelay.clientOf(any())).thenReturn(SocketAddress.inetSocketAddress(5000, address));
    }

    /** An internet-facing load balancer's listener, whose target answers with the client it was told. */
    private void relayedListener() throws Exception {
        guard();
        TargetGroup group = targetGroup("relayed", clientEchoingTarget());
        group.setProtocol("HTTP");
        Listener listener = listener("relayed", "HTTP");
        placed(listener, "internet-facing");
        publishRuntime(plane, listener, REGION, null, List.of(forward(listener, group)));
    }

    /** A target that answers with the client it was told. */
    private int clientEchoingTarget() throws Exception {
        return vertx.createHttpServer().requestHandler(request ->
                        request.response().end(request.getHeader("X-Forwarded-For"))).listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS).actualPort();
    }

    // Catches: a rule for an address range that serves every client, or none in the range.
    @Test
    void aSourceIpRuleServesOnlyClientsInItsRange() throws Exception {
        guard();
        Listener selected = listener("ranged", "HTTP");
        placed(selected, "internet-facing");
        publishRuntime(plane, selected, REGION, null, List.of(
                fromSource(selected, "in range", "10.0.0.0/8", "172.17.0.9/32"), fixedResponse(selected, "other")));
        awaitListening(sharedPort);
        String host = "ranged-1.elb.localhost.floci.io";

        assertTrue(httpGet(sharedPort, host).endsWith("other"));
        relayFor("172.17.0.9");
        assertTrue(httpGet(sharedPort, host).endsWith("in range"));
        relayFor("172.17.0.10");
        assertTrue(httpGet(sharedPort, host).endsWith("other"));
    }

    // Catches: a rule for an address range that takes the node's relay for the client.
    @Test
    void aSourceIpRuleServesNoClientThatTheNodesRelayHides() throws Exception {
        when(plane.elbV2Service.dedicatedListenerHost()).thenReturn("127.0.0.1");
        Listener selected = listener("hidden", "HTTP");
        publishRuntime(plane, selected, REGION, null, List.of(
                fromSource(selected, "in range", "127.0.0.0/8", "::/0"), fixedResponse(selected, "other")));

        assertTrue(httpGet(plane.dedicatedPort(selected.getListenerArn(), port -> false), "hidden").endsWith("other"));
    }

    // Catches: a rule for every address that serves nobody behind a node's relay, though every client is in it.
    @Test
    void aSourceIpRuleForEveryIpv4AddressServesTheClientsThatTheNodesRelayHides() throws Exception {
        when(plane.elbV2Service.dedicatedListenerHost()).thenReturn("127.0.0.1");
        Listener selected = listener("open", "HTTP");
        publishRuntime(plane, selected, REGION, null, List.of(
                fromSource(selected, "everyone", "10.0.0.0/8", "0.0.0.0/0"), fixedResponse(selected, "other")));

        assertTrue(httpGet(plane.dedicatedPort(selected.getListenerArn(), port -> false), "open").endsWith("everyone"));
    }

    // Catches: a rule for an address range that takes the node's relay, whose address is another, for the client.
    @Test
    void aSourceIpRuleServesTheClientsThatTheNodesRelayNames() throws Exception {
        nodeRelaysNameClients();
        Listener selected = listener("named", "HTTP");
        publishRuntime(plane, selected, REGION, null, List.of(
                fromSource(selected, "in range", "10.0.1.0/24", "2001:db8::/32"), fixedResponse(selected, "other")));
        int port = plane.dedicatedPort(selected.getListenerArn(), taken -> false);

        assertTrue(plane.readsPreface(selected.getListenerArn(), port));
        assertFalse(plane.readsPreface(selected.getListenerArn(), port + 1));
        assertTrue(through(RELAY, port, preface("10.0.1.9") + GET).endsWith("in range"));
        assertTrue(through(RELAY, port, preface("10.0.2.9") + GET).endsWith("other"));
        when(plane.elbV2Service.isNodeAddress("2001:db8:0:0:0:0:0:20", port)).thenReturn(true);
        assertTrue(through(RELAY, port, "PROXY TCP6 2001:db8::9 2001:db8::20 4000 80\r\n" + GET).endsWith("in range"));
        verify(plane.elbV2Service, atLeastOnce()).isNodeRelay(RELAY, port);
    }

    // Catches: a target told the relay's address, or whatever the client's own header says, in place of the client's.
    @Test
    void aTargetSeesTheClientThatTheNodesRelayNames() throws Exception {
        nodeRelaysNameClients();
        TargetGroup group = targetGroup("seen", clientEchoingTarget());
        group.setProtocol("HTTP");
        Listener selected = listener("seen", "HTTP");
        publishRuntime(plane, selected, REGION, null, List.of(forward(selected, group)));

        assertTrue(through(RELAY, plane.dedicatedPort(selected.getListenerArn(), taken -> false),
                preface("10.0.1.9") + GET).endsWith("\r\n\r\n10.0.1.9"));
    }

    // Catches: a client that chooses its own address, by a preface it sends to a listener's own socket itself: one
    // that claims an address in a rule's range, or to be the relay itself.
    @ParameterizedTest
    @CsvSource({"HTTP,10.0.1.9", "HTTP,127.0.0.3", "TCP,10.0.1.9", "TCP,127.0.0.3"})
    void aPrefaceFromAnyPeerButTheNodesRelayIsNotBelieved(String protocol, String claimed) throws Exception {
        nodeRelaysNameClients();
        AtomicInteger reached = new AtomicInteger();
        NetServer target = vertx.createNetServer(new NetServerOptions().setHost("127.0.0.1").setPort(0));
        target.connectHandler(socket -> {
            reached.incrementAndGet();
            socket.handler(request ->
                    socket.end(Buffer.buffer("HTTP/1.1 200 OK\r\nContent-Length: 7\r\n\r\nreached")));
        });
        TargetGroup group = targetGroup("forged", target.listen().toCompletionStage().toCompletableFuture()
                .get(10, TimeUnit.SECONDS).actualPort());
        group.setProtocol(protocol);
        Listener selected = listener("forged", protocol);
        publishRuntime(plane, selected, REGION, null, List.of(forward(selected, group)));
        int port = plane.dedicatedPort(selected.getListenerArn(), taken -> false);

        assertEquals("", through(WORKLOAD, port, preface(claimed) + GET));
        assertEquals("", through(WORKLOAD, port, "PROXY TCP4 " + claimed + " 127.0.0.1 4000 " + port + "\r\n" + GET));
        assertEquals("", through(WORKLOAD, port, "PROXY UNKNOWN\r\n" + GET));
        assertEquals("", through(WORKLOAD, port, GET));
        assertEquals(0, reached.get());

        assertTrue(through(RELAY, port, preface("10.0.1.9") + GET).endsWith("reached"));
        assertEquals(1, reached.get());
    }

    // Catches: a workload of another VPC served as the node's client, as it dialled the relay on Floci's own network.
    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "TCP"})
    void aClientThatDialledTheNodesRelayAtAnotherAddressIsRefused(String protocol) throws Exception {
        nodeRelaysNameClients();
        Listener selected = listener("round", protocol);
        publishRuntime(plane, selected, REGION, null, List.of("HTTP".equals(protocol)
                ? fixedResponse(selected, "reached") : forward(selected, targetGroup("round", target("reached")))));
        int port = plane.dedicatedPort(selected.getListenerArn(), taken -> false);

        assertEquals("", through(RELAY, port, "PROXY TCP4 10.0.1.9 172.18.0.9 4000 80\r\n" + GET));
        assertTrue(through(RELAY, port, preface("10.0.1.9") + GET).endsWith("reached"));
    }

    // Catches: a workload of another VPC served as the node's client, as it sent to the node's address by way of the
    // relay's own on Floci's network.
    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "TCP"})
    void aClientOnTheNetworkTheNodesRelaySharesWithFlociIsRefused(String protocol) throws Exception {
        nodeRelaysNameClients();
        Listener selected = listener("around", protocol);
        publishRuntime(plane, selected, REGION, null, List.of("HTTP".equals(protocol)
                ? fixedResponse(selected, "reached") : forward(selected, targetGroup("around", target("reached")))));
        int port = plane.dedicatedPort(selected.getListenerArn(), taken -> false);

        assertEquals("", through(RELAY, port, preface("127.0.0.9") + GET));
        assertTrue(through(RELAY, port, preface("10.0.1.9") + GET).endsWith("reached"));
    }

    // Catches: a client behind the relay that chooses its address by sending a preface of its own after the relay's.
    @Test
    void aClientsOwnPrefaceIsNoneOfTheNodesRelays() throws Exception {
        nodeRelaysNameClients();
        Listener selected = listener("twice", "HTTP");
        publishRuntime(plane, selected, REGION, null, List.of(
                fromSource(selected, "in range", "10.0.1.0/24"), fixedResponse(selected, "other")));

        assertFalse(through(RELAY, plane.dedicatedPort(selected.getListenerArn(), taken -> false),
                preface("172.16.0.9") + preface("10.0.1.9") + GET).contains("in range"));
    }

    // Catches: a client that turns into the relay when it asks to upgrade to HTTP/2 on a plain listener, which is refused.
    @Test
    void aClientThatAsksForHttp2OnAPlainListenerIsStillTheOneTheNodesRelayNames() throws Exception {
        nodeRelaysNameClients();
        Listener selected = listener("upgraded", "HTTP");
        publishRuntime(plane, selected, REGION, null, List.of(
                fromSource(selected, "in range", "10.0.1.0/24"), fixedResponse(selected, "other")));

        String answer = through(RELAY, plane.dedicatedPort(selected.getListenerArn(), taken -> false),
                preface("10.0.1.9") + "GET / HTTP/1.1\r\nHost: x\r\nConnection: Upgrade, HTTP2-Settings\r\n"
                        + "Upgrade: h2c\r\nHTTP2-Settings: AAMAAABkAAQAAP__\r\n\r\n", "in range");

        assertTrue(answer.contains("in range"), answer);
    }

    // Catches: a plain listener's own node address forwarding a request line whose version is neither HTTP/1.0 nor HTTP/1.1.
    @Test
    void aNodeRequestWithAnUnknownHttpVersionIsAnsweredWith505() throws Exception {
        nodeRelaysNameClients();
        Listener selected = listener("refused", "HTTP");
        publishRuntime(plane, selected, REGION, null, List.of(
                fromSource(selected, "in range", "10.0.1.0/24"), fixedResponse(selected, "other")));

        String answer = through(RELAY, plane.dedicatedPort(selected.getListenerArn(), taken -> false),
                preface("10.0.1.9") + "GET / HTTP/2.0\r\nHost: x\r\n\r\n");

        // Either refusal: our handler's 505, or Vert.x's own 501 for a request line it does not take, as it answers
        // when the PROXY preface comes first. Nothing is forwarded in both cases.
        String status = answer.split(" ")[1];
        assertTrue(status.equals("505") || status.equals("501"), answer);
        assertFalse(answer.contains("in range"), answer);
    }

    // Catches: TLS taken to begin the connection, before the relay's preface.
    @ParameterizedTest
    @ValueSource(strings = {"HTTPS", "TLS"})
    void aNodesRelayNamesItsClientAheadOfTheTlsHandshake(String protocol) throws Exception {
        nodeRelaysNameClients();
        when(plane.elbV2Service.hasNetworkNodes(eq(REGION), anyString())).thenReturn(true);
        String arn = "arn:aws:acm:us-east-1:000000000000:certificate/named";
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION), eq(arn)))
                .thenReturn(material("named", certificate("named.example.test")));
        Listener selected = listener("secure", protocol);
        selected.setDefaultCertificate(arn);
        publishRuntime(plane, selected, REGION, null, "HTTPS".equals(protocol)
                ? List.of(fromSource(selected, "in range", "10.0.1.0/24"), fixedResponse(selected, "other"))
                : List.of(forward(selected, targetGroup("secure", target("in range")))));
        int port = plane.dedicatedPort(selected.getListenerArn(), taken -> false);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {new TrustingManager()}, null);

        try (Socket raw = connect(RELAY, port)) {
            raw.getOutputStream().write(preface("10.0.1.9").getBytes(StandardCharsets.US_ASCII));
            try (Socket socket = context.getSocketFactory().createSocket(raw, "named.example.test", port, true)) {
                socket.getOutputStream().write(GET.getBytes(StandardCharsets.US_ASCII));
                assertTrue(new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                        .endsWith("in range"));
            }
        }
    }

    private static final String GET = "GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n";
    /** The container that relays a node of each load balancer, and one that relays none, by the loopback address each has. */
    private static final String RELAY = "127.0.0.3";
    private static final String WORKLOAD = "127.0.0.4";

    /** Has the listeners' own sockets on an address where Docker tells which container a connection is from. */
    private void nodeRelaysNameClients() {
        when(plane.elbV2Service.dedicatedListenerHost()).thenReturn("127.0.0.1");
        when(plane.elbV2Service.relaysNameClients("127.0.0.1")).thenReturn(true);
        when(plane.elbV2Service.isNodeRelay(eq(RELAY), anyInt())).thenReturn(true);
        when(plane.elbV2Service.isNodeAddress(eq("10.0.1.20"), anyInt())).thenReturn(true);
        plane.listenerAddresses = new HostListenerAddresses(null, () -> "127.0.0.1", null, null, address -> false) {
            @Override
            public List<String> resolve(Optional<String> configured, HostListenerAddresses.Listener listener) {
                return List.of("127.0.0.1");
            }

            @Override
            public boolean onOneNetwork(String address, String other) {
                return address.startsWith("127.0.0.") && RELAY.equals(other);
            }

            @Override
            public ConnectionAdmission forContainers(Predicate<String> container) {
                return new ConnectionAdmission() {
                    @Override
                    public Verdict verdict(InetAddress local, InetAddress peer) {
                        return Verdict.READ_DOCKER;
                    }

                    @Override
                    public boolean admits(InetAddress local, InetAddress peer) {
                        return container.test(peer.getHostAddress());
                    }
                };
            }
        };
    }

    /** A relay's preface for a connection of {@code client} to the node. */
    private static String preface(String client) {
        return "PROXY TCP4 " + client + " 10.0.1.20 4000 80\r\n";
    }

    private static Socket connect(String from, int port) throws IOException {
        Socket socket = new Socket();
        socket.bind(new InetSocketAddress(from, 0));
        socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
        socket.setSoTimeout(5000);
        return socket;
    }

    /** What the port answers {@code sent} on a connection from {@code from}; empty when it closes unanswered. */
    private static String through(String from, int port, String sent) throws IOException {
        return through(from, port, sent, null);
    }

    /** As above, reading until the answer holds {@code awaited} on a connection that stays open. */
    private static String through(String from, int port, String sent, String awaited) throws IOException {
        StringBuilder answer = new StringBuilder();
        try (Socket socket = connect(from, port)) {
            socket.getOutputStream().write(sent.getBytes(StandardCharsets.US_ASCII));
            byte[] buffer = new byte[4096];
            int read;
            while ((awaited == null || answer.indexOf(awaited) < 0)
                    && (read = socket.getInputStream().read(buffer)) >= 0) {
                answer.append(new String(buffer, 0, read, StandardCharsets.ISO_8859_1));
            }
        } catch (SocketException closed) {
            return answer.toString();
        }
        return answer.toString();
    }

    /** "The condition is satisfied if one of them is found in the query string" (QueryStringConditionConfig). */
    @Test
    void aQueryStringConditionMatchesOneOfItsPairs() throws Exception {
        when(plane.elbV2Service.dedicatedListenerHost()).thenReturn("127.0.0.1");
        Listener selected = listener("query", "HTTP");
        RuleCondition condition = new RuleCondition();
        condition.setField("query-string");
        condition.setQueryStringValues(List.of(pair("version", "v1"), pair(null, "*example*")));
        publishRuntime(plane, selected, REGION, null, List.of(
                ruleOn(selected, "found", condition), fixedResponse(selected, "other")));
        int port = plane.dedicatedPort(selected.getListenerArn(), taken -> false);

        assertTrue(httpGet(port, "query", "/?version=v1").endsWith("found"));
        assertTrue(httpGet(port, "query", "/?version=v2&q=an-example").endsWith("found"));
        assertTrue(httpGet(port, "query", "/?version=v2").endsWith("other"));
        assertTrue(httpGet(port, "query", "/").endsWith("other"));
    }

    private static RuleCondition.QueryStringPair pair(String key, String value) {
        RuleCondition.QueryStringPair pair = new RuleCondition.QueryStringPair();
        pair.setKey(key);
        pair.setValue(value);
        return pair;
    }

    // Catches: a stored condition that restricts nothing because Floci can't read it, as an older Floci accepted it.
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"source-ips", "http-header", "query-string"})
    void aStoredConditionThatTellsNothingMatchesNoRequest(String field) throws Exception {
        when(plane.elbV2Service.dedicatedListenerHost()).thenReturn("127.0.0.1");
        Listener selected = listener("unread", "HTTP");
        RuleCondition condition = new RuleCondition();
        condition.setField(field);
        publishRuntime(plane, selected, REGION, null, List.of(
                ruleOn(selected, "restricted", condition), fixedResponse(selected, "other")));

        assertTrue(httpGet(plane.dedicatedPort(selected.getListenerArn(), port -> false), "unread").endsWith("other"));
    }

    /** A rule before the default one, for clients in {@code blocks}. */
    private static Rule fromSource(Listener listener, String body, String... blocks) {
        RuleCondition condition = new RuleCondition();
        condition.setField("source-ip");
        condition.setSourceIpValues(List.of(blocks));
        return ruleOn(listener, body, condition);
    }

    private static Rule ruleOn(Listener listener, String body, RuleCondition condition) {
        Rule rule = fixedResponse(listener, body);
        rule.setRuleArn(listener.getListenerArn().replace(":listener/", ":listener-rule/") + "/source");
        rule.setPriority("1");
        rule.setDefault(false);
        rule.setConditions(List.of(condition));
        return rule;
    }

    /** Where the TLS proxy sends a connection for the listener's load balancer; null until its server listens. */
    private ServerNameTarget proxiedBackend() {
        ArgumentCaptor<ServerNameRoute> routes = ArgumentCaptor.forClass(ServerNameRoute.class);
        verify(plane.tlsProxyServer, atLeastOnce()).routeServerNames(any(), routes.capture());
        return routes.getAllValues().stream()
                .map(route -> route.resolve(sharedPort, "proxied-1.elb.localhost.floci.io", false))
                .filter(Objects::nonNull).findFirst().orElse(null);
    }

    /** What the port answers a request over TLS; empty when it closes unanswered. */
    private static String secureAnswer(int port) throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {new TrustingManager()}, null);
        try (Socket socket = context.getSocketFactory().createSocket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
            socket.setSoTimeout(5000);
            socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: proxied\r\nConnection: close\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (SocketException closed) {
            return "";
        }
    }

    private static final VpcResource PLACE = NamedVpcs.named(ACCOUNT, REGION, "vpc-1", "subnet-1", "subnet-2");

    private RecordingVpcAdmission guard() {
        when(plane.elbV2Service.dedicatedListenerHost()).thenReturn("127.0.0.1");
        RecordingVpcAdmission admission = new RecordingVpcAdmission();
        plane.listenerAddresses = admission;
        plane.vpcResources = new NamedVpcs();
        return admission;
    }

    /** The listener's load balancer, of {@code scheme}, at {@link #PLACE}. */
    private LoadBalancer placed(Listener listener, String scheme) {
        LoadBalancer balancer = plane.elbV2Service.getLoadBalancer(REGION, listener.getLoadBalancerArn());
        balancer.setScheme(scheme);
        balancer.setVpcId("vpc-1");
        balancer.setAvailabilityZones(Stream.of("subnet-1", "subnet-2").map(id -> {
            AvailabilityZone zone = new AvailabilityZone();
            zone.setSubnetId(id);
            return zone;
        }).toList());
        when(plane.elbV2Service.getLoadBalancerForListener(REGION, listener.getListenerArn(),
                listener.getLoadBalancerArn())).thenReturn(balancer);
        return balancer;
    }

    private Rule answering(Listener listener) throws Exception {
        return "TCP".equals(listener.getProtocol()) ? forward(listener, targetGroup("answer", target("answer")))
                : fixedResponse(listener, "answer");
    }

    /** What the port answers a request that names another client in its headers; empty when it closes unanswered. */
    private static String unanswered(int port) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
            socket.setSoTimeout(5000);
            try {
                socket.getOutputStream().write(("GET / HTTP/1.1\r\nHost: inside-1.elb.localhost.floci.io\r\n"
                        + "X-Forwarded-For: 10.0.0.5\r\nForwarded: for=10.0.0.5\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            } catch (SocketException closed) {
                return "";
            }
        }
    }

    private static void awaitListening(int port) {
        await().atMost(10, TimeUnit.SECONDS).ignoreExceptionsInstanceOf(IOException.class).untilAsserted(() -> {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 1000);
            }
        });
    }

    private Listener listener(String name, String protocol) {
        String family = "TLS".equals(protocol) || "TCP".equals(protocol) ? "net" : "app";
        String lbArn = "arn:aws:elasticloadbalancing:us-east-1:" + ACCOUNT + ":loadbalancer/" + family + "/" + name + "/1";
        LoadBalancer lb = new LoadBalancer();
        lb.setLoadBalancerArn(lbArn);
        lb.setDnsName(name + "-1.elb.localhost.floci.io");
        when(plane.elbV2Service.getLoadBalancer(REGION, lbArn)).thenReturn(lb);
        Listener listener = new Listener();
        listener.setListenerArn("arn:aws:elasticloadbalancing:us-east-1:" + ACCOUNT + ":listener/" + family + "/" + name
                + "/1/" + name);
        listener.setLoadBalancerArn(lbArn);
        listener.setPort(sharedPort);
        listener.setProtocol(protocol);
        return listener;
    }

    private static Rule fixedResponse(Listener listener, String body) {
        Action action = new Action();
        action.setType("fixed-response");
        action.setFixedResponseStatusCode("200");
        action.setFixedResponseMessageBody(body);
        return defaultRule(listener, action);
    }

    private static Rule forward(Listener listener, TargetGroup targetGroup) {
        Action action = new Action();
        action.setType("forward");
        action.setTargetGroupArn(targetGroup.getTargetGroupArn());
        return defaultRule(listener, action);
    }

    private static Rule defaultRule(Listener listener, Action action) {
        Rule rule = new Rule();
        rule.setRuleArn(listener.getListenerArn().replace(":listener/", ":listener-rule/") + "/default");
        rule.setListenerArn(listener.getListenerArn());
        rule.setPriority("default");
        rule.setDefault(true);
        rule.setActions(List.of(action));
        rule.setConditions(List.of());
        return rule;
    }

    private TargetGroup targetGroup(String name, int targetPort) {
        TargetGroup group = new TargetGroup();
        group.setTargetGroupArn("arn:aws:elasticloadbalancing:us-east-1:" + ACCOUNT + ":targetgroup/" + name + "/1");
        group.setTargetType("ip");
        group.setProtocol("TCP");
        group.setPort(targetPort);
        TargetDescription target = new TargetDescription();
        target.setId("127.0.0.1");
        target.setPort(targetPort);
        group.setTargets(List.of(target));
        when(plane.elbV2Service.getTargetGroup(REGION, group.getTargetGroupArn())).thenReturn(group);
        return group;
    }

    /** A target that greets each connection with {@code greeting} and closes it. */
    private int target(String greeting) throws Exception {
        return listen(new NetServerOptions(), socket -> socket.end(Buffer.buffer(greeting)));
    }

    /** A client of a new NLB TLS listener that forwards to a TLS target group with a target on {@code targetPort}. */
    private SSLSocket connectThroughTlsListener(int targetPort) throws Exception {
        String host = "secure.example.test";
        CertificateMaterial cert = material("secure", certificate(host));
        Listener node = listener("secure", "TLS");
        node.setDefaultCertificate(cert.arn());
        when(plane.elbV2Service.hasNetworkNodes(REGION, node.getLoadBalancerArn())).thenReturn(true);
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION), eq(cert.arn()))).thenReturn(cert);
        TargetGroup group = targetGroup("encrypted", targetPort);
        group.setProtocol("TLS");
        publishRuntime(plane, node, REGION, null, List.of(forward(node, group)));
        int port = plane.dedicatedPort(node.getListenerArn(), candidate -> false);
        SSLContext trust = TlsTrust.trusting(Pem.parseCertificate(cert.certificateBody()));
        return ElbV2TlsReadiness.openTlsConnection(trust, host, port, 5000, "HTTPS");
    }

    private static NetServerOptions tlsTarget() {
        NetServerOptions options = new NetServerOptions();
        ElbV2TlsTargets.selfSigned(options, "target.example.test");
        return options;
    }

    private int listen(NetServerOptions options, Handler<NetSocket> onConnect) throws Exception {
        NetServer server = vertx.createNetServer(options
                .setHost(InetAddress.getLoopbackAddress().getHostAddress()).setPort(0));
        server.connectHandler(onConnect);
        return server.listen().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS).actualPort();
    }

    private static String readGreeting(int port) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
            socket.setSoTimeout(5000);
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String httpGet(int port, String host) throws IOException {
        return httpGet(port, host, "/");
    }

    private static String httpGet(int port, String host, String target) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET " + target + " HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = socket.getInputStream();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    // Catches: no answer to a client that ends its side after its request, as `printf ... | socat` does, while the
    // listener waits to learn which VPC it is in.
    @Test
    void aClientThatEndedItsSideIsAnsweredOnceItsVpcIsKnown() throws Exception {
        when(plane.elbV2Service.dedicatedListenerHost()).thenReturn("127.0.0.1");
        plane.listenerAddresses = new HostListenerAddresses(null, () -> "127.0.0.1", null, null, address -> false) {
            @Override
            public List<String> resolve(Optional<String> configured, HostListenerAddresses.Listener listener) {
                return List.of("127.0.0.1");
            }

            @Override
            public ConnectionAdmission forVpc(Supplier<VpcResource> resource) {
                return new ConnectionAdmission() {
                    @Override
                    public Verdict verdict(InetAddress local, InetAddress peer) {
                        return Verdict.READ_DOCKER;
                    }

                    @Override
                    public boolean admits(InetAddress local, InetAddress peer) {
                        try {
                            Thread.sleep(200);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return true;
                    }
                };
            }
        };
        Listener selected = listener("waits", "HTTP");
        publishRuntime(plane, selected, REGION, null, List.of(fixedResponse(selected, "waits")));

        try (Socket client = new Socket(InetAddress.getLoopbackAddress(),
                plane.dedicatedPort(selected.getListenerArn(), candidate -> false))) {
            client.setSoTimeout(5000);
            client.getOutputStream().write("GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            client.shutdownOutput();
            String answer = new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(answer.startsWith("HTTP/1.1 200") && answer.endsWith("waits"), answer);
        }
    }

    // Catches: what a client sent lost because it ended its side before its target's connection was made, as `nc` does.
    @ParameterizedTest
    @CsvSource({"1,true", "65536,true", "1,false", "65536,false"})
    void aTargetGetsAllAClientSentThatThenEndedItsSide(int size, boolean onlyItsSide) throws Exception {
        BlockingQueue<Integer> received = new LinkedBlockingQueue<>();
        Listener selected = listener("oneway", "TCP");
        int targetPort = listen(new NetServerOptions(), socket -> {
            AtomicInteger total = new AtomicInteger();
            socket.handler(bytes -> total.addAndGet(bytes.length()));
            socket.closeHandler(ignored -> received.add(total.get()));
        });
        publishRuntime(plane, selected, REGION, null,
                List.of(forward(selected, targetGroup("oneway", targetPort))));
        int port = plane.dedicatedPort(selected.getListenerArn(), candidate -> false);

        List<Integer> arrived = new ArrayList<>();
        for (int attempt = 0; attempt < 20; attempt++) {
            try (Socket client = new Socket(InetAddress.getLoopbackAddress(), port)) {
                client.getOutputStream().write(new byte[size]);
                if (onlyItsSide) {
                    client.shutdownOutput();
                } else {
                    client.close();
                }
                arrived.add(received.poll(5, TimeUnit.SECONDS));
            }
        }

        assertEquals(Collections.nCopies(20, size), arrived);
    }

    // Catches: no answer for a client that ends its side once it has sent its request, as `nc` does.
    @ParameterizedTest
    @ValueSource(ints = {1, 65536, 5_000_000})
    void aClientThatEndedItsSideGetsItsAnswer(int size) throws Exception {
        byte[] sent = Arrays.copyOf(LastBytes.sent(), size);
        Listener selected = listener("halfway", "TCP");
        try (ServerSocket targets = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            publishRuntime(plane, selected, REGION, null,
                    List.of(forward(selected, targetGroup("halfway", targets.getLocalPort()))));
            int port = plane.dedicatedPort(selected.getListenerArn(), candidate -> false);
            Thread.ofVirtual().start(() -> answerEachRequestAtItsEnd(targets));

            for (int attempt = 0; attempt < 5; attempt++) {
                try (Socket client = new Socket(InetAddress.getLoopbackAddress(), port)) {
                    client.setSoTimeout(10_000);
                    client.getOutputStream().write(sent);
                    client.shutdownOutput();
                    assertArrayEquals(sent, client.getInputStream().readAllBytes());
                }
            }
        }
    }

    /** A target that reads a request to its end, waits a moment and sends it back. */
    private static void answerEachRequestAtItsEnd(ServerSocket targets) {
        while (!targets.isClosed()) {
            try (Socket socket = targets.accept()) {
                byte[] request = socket.getInputStream().readAllBytes();
                Thread.sleep(50);
                socket.getOutputStream().write(request);
            } catch (IOException | InterruptedException over) {
                // The next request fails its own assertion.
            }
        }
    }

    // Catches: the end of what a target sent lost because it closed while the client was still reading.
    @Test
    void aSlowClientGetsAllThatItsTargetSentBeforeItClosed() throws Exception {
        Listener selected = listener("answer", "TCP");
        int targetPort = listen(new NetServerOptions(), socket -> {
            socket.write(Buffer.buffer(LastBytes.sent()));
            socket.close();
        });
        publishRuntime(plane, selected, REGION, null, List.of(forward(selected, targetGroup("answer", targetPort))));

        try (Socket client = slowReader()) {
            client.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(),
                    plane.dedicatedPort(selected.getListenerArn(), candidate -> false)));
            Thread.sleep(500);
            assertArrayEquals(LastBytes.sent(), client.getInputStream().readAllBytes());
        }
    }

    // Catches: a connection kept open to a target that does not read, by bytes of a client that has closed, or of one
    // whose listener is gone.
    @ParameterizedTest
    @ValueSource(strings = {"idle timeout", "removed listener"})
    void aTargetWhoseBytesStillWaitIsClosed(String reason) throws Exception {
        boolean idle = reason.equals("idle timeout");
        Listener selected = listener("stuck", "TCP");
        selected.setAttributes(Map.of("tcp.idle_timeout.seconds", idle ? "1" : "350"));
        when(plane.elbV2Service.getListener(REGION, selected.getListenerArn())).thenReturn(selected);
        try (ServerSocket targets = new ServerSocket()) {
            targets.setReceiveBufferSize(65536);
            targets.setSoTimeout(10_000);
            targets.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            publishRuntime(plane, selected, REGION, null,
                    List.of(forward(selected, targetGroup("stuck", targets.getLocalPort()))));
            int port = plane.dedicatedPort(selected.getListenerArn(), candidate -> false);

            try (Socket client = new Socket(InetAddress.getLoopbackAddress(), port); Socket target = targets.accept()) {
                target.setSoTimeout(10_000);
                Thread.ofVirtual().start(() -> sendAll(client, idle));
                // Nothing here shows when the idle timer fired, and reading too early keeps the connection alive.
                Thread.sleep(idle ? 6000 : 500);
                if (!idle) {
                    removeRuntime(plane, selected.getListenerArn(), sharedPort);
                }
                byte[] arrived = target.getInputStream().readAllBytes();

                assertArrayEquals(Arrays.copyOf(LastBytes.sent(), arrived.length), arrived);
                assertTrue(!idle || arrived.length < LastBytes.sent().length, "the idle timeout did not end it");
            }
        }
    }

    private static void sendAll(Socket client, boolean thenClose) {
        try {
            client.getOutputStream().write(LastBytes.sent());
            if (thenClose) {
                client.close();
            }
        } catch (IOException listenerWentFirst) {
            // What arrived at the target is what counts.
        }
    }

    private static Socket slowReader() throws IOException {
        Socket socket = new Socket();
        socket.setReceiveBufferSize(65536);
        socket.setSoTimeout(10_000);
        return socket;
    }

    /** The socket closes on its event loop, a moment after the call that closes it returns. */
    private static void assertRefused(int port) {
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() -> assertThrows(ConnectException.class, () -> {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
            }
        }));
    }

    private static X509Certificate serverCertificate(int port, String serverName) throws Exception {
        try (SSLSocket socket = handshake(port, serverName)) {
            return (X509Certificate) socket.getSession().getPeerCertificates()[0];
        }
    }

    /** A TLS connection for {@code serverName} whose client offers {@code protocols} with ALPN. */
    private static SSLSocket handshake(int port, String serverName, String... protocols) throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {new TrustingManager()}, null);
        SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket();
        try {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
            socket.setSoTimeout(5000);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setServerNames(List.of(new SNIHostName(serverName)));
            parameters.setApplicationProtocols(protocols);
            socket.setSSLParameters(parameters);
            socket.startHandshake();
            return socket;
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    private HttpClient http2Client(ClientCertificates.Identity identity) {
        HttpClientOptions options = new HttpClientOptions().setSsl(true).setTrustAll(true).setVerifyHost(false)
                .setForceSni(true).setUseAlpn(true).setAlpnVersions(List.of(HttpVersion.HTTP_2))
                .setProtocolVersion(HttpVersion.HTTP_2)
                .setInitialSettings(new Http2Settings().setMaxHeaderListSize(ElbV2DataPlane.MAX_REQUEST_HEADER_SIZE));
        if (identity != null) {
            options.setKeyCertOptions(new PemKeyCertOptions()
                    .setCertValue(Buffer.buffer(identity.pem()))
                    .setKeyValue(Buffer.buffer(privateKeyPem(identity))));
        }
        return vertx.createHttpClient(options);
    }

    private static String privateKeyPem(ClientCertificates.Identity identity) {
        return "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                        .encodeToString(identity.key().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
    }

    private static RequestOptions requestTo(int port, String host, String path) {
        return new RequestOptions().setHost(host).setPort(port).setURI(path)
                .setServer(SocketAddress.inetSocketAddress(port, "127.0.0.1"));
    }

    /**
     * Sends {@code request} and reads the status and body of its answer. The reader is there before the request leaves:
     * a body that arrives before its reader is lost, and reads as empty.
     */
    private static Future<String> answer(HttpClientRequest request) {
        Future<String> answer = request.response().compose(response -> response.body().map(body ->
                response.statusCode() + " " + body));
        request.end();
        return answer;
    }

    private static Future<String> answerLater(HttpClient client, int port, String host, String path) {
        return client.request(requestTo(port, host, path)).compose(ElbV2DedicatedListenerSocketTest::answer);
    }

    private static String answerTo(HttpClientRequest request) throws Exception {
        return awaitFuture(answer(request));
    }

    /** The answer of a request, or {@code refused} when the connection is closed without one. */
    private static String answerOrRefusal(HttpClient client, int port) {
        try {
            return awaitFuture(answerLater(client, port, VERIFY_HOST, "/"));
        } catch (ExecutionException refused) {
            return "refused";
        } catch (Exception other) {
            throw new IllegalStateException(other);
        }
    }

    private static <T> T awaitFuture(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private static CertificateGenerator.GeneratedCertificate certificate(String host) {
        return new CertificateGenerator().generateSelfSignedCertificate(host, List.of(), KeyAlgorithm.RSA_2048);
    }

    private static CertificateMaterial material(String name, CertificateGenerator.GeneratedCertificate pair) {
        return new CertificateMaterial("arn:aws:acm:us-east-1:000000000000:certificate/" + name,
                pair.certificatePem(), pair.privateKeyPem(), null);
    }

    /** Trusts the listener's self-signed certificate, which is what the test reads back. */
    private static final class TrustingManager implements X509TrustManager {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
