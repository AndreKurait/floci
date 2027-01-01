package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.LoadBalancerProxySources.Backend;
import io.floci.aws.config.TlsProxyFixture;
import io.floci.aws.config.TlsProxyServer;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.CertificateReferenceResolver.CertificateMaterial;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.tls.TlsCertificateGenerator.GeneratedCertificate;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.ec2.CallerRelay;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager.CallerTarget;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager.Namespace;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.ClientCertificateIdentityFilter;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.MutualAuthentication;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.testing.ClientCertificates;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TlsTrust;
import io.floci.aws.testutil.FreePorts;
import io.floci.aws.testutil.LogCapture;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.PemKeyCertOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;
import org.mockito.verification.VerificationMode;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.stream.Collectors;

import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.publishRuntime;
import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.removeRuntime;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A network load balancer's TLS listener ends TLS with its certificate on the load balancer's frontends and relays
 * the decrypted bytes to its target, as a PrivateLink endpoint's client reaches it. None takes a port of Floci's own
 * address; an internet-facing load balancer's is reached there by name. A TCP listener's frontends relay the bytes as
 * they are.
 */
@ResourceLock(ParallelLocks.PORTS)
@Timeout(40)
class ElbV2NetworkTlsListenerTest {
    private static final String REGION = "us-west-2";
    private static final String ACCOUNT = "111111111111";
    private static final String LB = "arn:aws:elasticloadbalancing:" + REGION + ":" + ACCOUNT
            + ":loadbalancer/net/edge/1";
    private static final String LISTENER = "arn:aws:elasticloadbalancing:" + REGION + ":" + ACCOUNT
            + ":listener/net/edge/1/2";
    private static final String TG = "arn:aws:elasticloadbalancing:" + REGION + ":" + ACCOUNT
            + ":targetgroup/edge-tg/3";
    private static final String ANSWER = "target got: ping";

    private final Vertx vertx = Vertx.vertx();
    private final ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
    private final GeneratedCertificate certificate = certificate("router.example.test", "edge.elb.example.test");
    private NetServer target;
    private ElbV2DataPlane plane;

    @AfterEach
    void close() throws Exception {
        if (plane != null) {
            plane.shutdown();
        }
        if (target != null) {
            target.close();
        }
        await(vertx.close());
    }

    /** A TLS target group's target speaks only TLS, with a certificate that nobody trusts, which AWS does not check. */
    @ParameterizedTest
    @ValueSource(strings = {"TCP", "TLS"})
    void terminatesTlsWithTheListenersCertificateAndRelaysTheBytesToTheTarget(String targetProtocol) throws Exception {
        start(loopback(targetProtocol, certificate("target.example.test")), ElbV2NetworkTlsListenerTest::echo);
        plane.elbV2Service.getTargetGroup(REGION, TG).setProtocol(targetProtocol);
        publish(listener("TLS", 443));

        Backend backend = published(443);
        assertTrue(backend.tls());

        try (SSLSocket client = open(trust(certificate), backend.port())) {
            // The certificate served is the one the listener's CertificateArn resolves to, for the name it covers.
            assertEquals(Pem.parseCertificate(certificate.certificatePem()),
                    client.getSession().getPeerCertificates()[0]);
            assertEquals(ANSWER, ping(client));
        }
        // A client that does not trust the listener's certificate cannot connect: the listener does present it.
        assertThrows(SSLHandshakeException.class,
                () -> open(trust(certificate("other.example.test")), backend.port()));
        // A plain TCP client does not reach the target: the listener only speaks TLS.
        try (Socket plain = tcp(backend.port(), "PROXY TCP4 192.0.2.1 192.0.2.2 1 443\r\n")) {
            plain.setSoTimeout(2000);
            assertFalse(ping(plain).contains("target got"));
        } catch (SocketTimeoutException silent) {
            // The listener waits for a TLS handshake and sends nothing.
        }

        removeRuntime(plane, LISTENER, 443);
        verify(networks, timeout(10_000)).withdrawFrontend(eq(LISTENER), any());
    }

    /**
     * Pin (exposure-reviewer, fork #1740): ModifyListener from TCP to TLS on a network load balancer whose TLS is not
     * live on Floci's address keeps the TLS stream it starts. The TCP binding it replaces is dropped first; dropping
     * it after the TLS publication forgot the frontend selection and closed the owned listener under the same ARN.
     * Fails before the fix: the TLS stream is closed, so no client reaches the target, and the last frontend change
     * for the listener is a forget.
     */
    @Test
    void aTcpListenerModifiedToTlsKeepsTheTlsStreamAndItsFrontend() throws Exception {
        start();
        int port = FreePorts.anyInterfacePort();
        Listener listener = listener("TCP", port);
        publish(listener);
        published(port);

        servesTls(listener, certificate);
        publish(listener, port);

        Backend tls = published(port, timeout(10_000).atLeast(2));
        assertTrue(tls.tls(), "the frontend's last backend is the TLS stream");
        assertRelaysToTheTarget(trust(certificate), tls.port());
        verify(networks, atLeastOnce()).selectFrontend(LISTENER, LB, port);
        assertEquals("selectFrontend", lastFrontendChange(), "the TLS listener's frontend stays selected");
    }

    /**
     * Pin (exposure-reviewer, fork #1740): a network TLS listener's stream whose frontend publication fails starts
     * again after the retry delay, as an owned listener on Floci's address does. Fails without the TLS branch of the
     * retry: the listener has no binding on Floci's address, so nothing starts its stream again and the frontend is
     * published once.
     */
    @Test
    void aNetworkTlsStreamWhoseFrontendPublicationFailsStartsAgain() throws Exception {
        doThrow(new IllegalStateException("the frontend is not ready")).doNothing()
                .when(networks).publishFrontend(eq(LISTENER), eq(LB), eq(443), any(), any());
        start();
        publish(listener("TLS", 443));

        Backend retried = published(443, timeout(10_000).times(2));
        verify(networks, timeout(10_000)).withdrawFrontend(eq(LISTENER), any());
        assertTrue(retried.tls(), "the retried backend is the TLS stream");
        assertRelaysToTheTarget(trust(certificate), retried.port());
    }

    /**
     * A network load balancer reaches its ip targets through its own namespace, not from Floci's process, whichever
     * protocol its listener speaks and whether or not it has security groups, as this one has none: a listener that
     * dialled from outside it found no route to a VPC address, and its client saw the connection close.
     */
    @Test
    void aTlsListenerReachesItsIpTargetThroughItsLoadBalancersNamespace() throws Exception {
        start();
        publish(listener("TLS", 443));

        assertRelaysToTheTarget(trust(certificate), published(443).port());

        verify(networks).healthProbeProxy(any(), eq(LB));
    }

    /**
     * An instance target is reached like an ip target, from the load balancer's nodes at the instance's address in the
     * VPC. From Floci's own address, a rule of the instance that admits a range of addresses let nothing through.
     */
    @Test
    void aTcpListenerReachesItsInstanceTargetThroughItsLoadBalancersNamespace() throws Exception {
        start();
        TargetGroup group = plane.elbV2Service.getTargetGroup(REGION, TG);
        group.setTargetType("instance");
        group.getTargets().getFirst().setId("i-0123456789abcdef0");
        Instance instance = new Instance();
        instance.setContainerBridgeIp("127.0.0.1");
        plane.ec2Service = mock(Ec2Service.class);
        when(plane.ec2Service.findInstanceById(AwsArnUtils.parse(TG).accountId(), "i-0123456789abcdef0"))
                .thenReturn(instance);
        publish(listener("TCP", 443));

        try (Socket client = tcp(published(443).port(), "PROXY TCP4 192.0.2.1 192.0.2.2 1 443\r\n")) {
            assertEquals(ANSWER, ping(client));
        }
        verify(networks).healthProbeProxy(group, LB);
    }

    /**
     * The relay in a target's namespace takes a caller's connection before the target's security groups decide on it.
     * One that they refuse is not made again from the node, whose address they may admit.
     */
    @Test
    void aCallerThatTheTargetsGroupsRefuseIsNotConnectedFromTheNode() throws Exception {
        NetServer relay = vertx.createNetServer(new NetServerOptions().setHost("127.0.0.1").setPort(CallerRelay.PORT))
                .connectHandler(socket -> socket.handler(opening -> socket.close()));
        await(relay.listen());
        try {
            assertEquals("", answerOfATlsTarget(false));
            verify(networks, never()).startCallerRelay(any());
        } finally {
            relay.close();
        }
    }

    /** Where no relay starts, the target sees the node, so its groups have to admit the caller before that. */
    @ParameterizedTest
    @CsvSource({"true, target got: ping", "false, ''"})
    void withoutARelayTheNodeConnectsForACallerThatTheTargetsGroupsAdmit(boolean admitted, String answer)
            throws Exception {
        doThrow(new IllegalStateException("no relay")).when(networks).startCallerRelay(any());

        assertEquals(answer, answerOfATlsTarget(admitted));
        verify(networks).startCallerRelay(any());
    }

    /**
     * What a client gets for "ping" from a TLS target that keeps its callers' addresses and that the node could reach.
     * Without an answer, checks that nothing connected to the target.
     */
    private String answerOfATlsTarget(boolean admitsCaller) throws Exception {
        AtomicInteger connections = new AtomicInteger();
        when(networks.callerTarget(eq(LB), any(), eq("192.0.2.1"), eq("192.0.2.2"), eq("127.0.0.1"), anyInt()))
                .thenReturn(Optional.of(
                        new CallerTarget(new Namespace("helper", "127.0.0.1"), true, false, admitsCaller)));
        start(loopback("TLS", certificate), socket -> {
            connections.incrementAndGet();
            echo(socket);
        });
        plane.elbV2Service.getTargetGroup(REGION, TG).setProtocol("TLS");
        publish(listener("TLS", 443));

        try (SSLSocket client = open(trust(certificate), published(443).port())) {
            String answer = ping(client);
            assertEquals(answer.isEmpty() ? 0 : 1, connections.get());
            return answer;
        }
    }

    /**
     * With proxy protocol version 2 a connection to a target begins with the addresses of the client and of the
     * listener, before the client's bytes and before the TLS of a TLS target group. This target takes no connection
     * without them.
     */
    @ParameterizedTest
    @CsvSource({"TCP, TCP", "TLS, TCP", "TLS, TLS"})
    void aTargetThatReadsTheProxyProtocolLearnsWhoseConnectionItGets(String protocol, String targetProtocol)
            throws Exception {
        start(loopback(targetProtocol, certificate).setUseProxyProtocol(true), socket -> socket.handler(buffer ->
                socket.write(socket.remoteAddress() + " at " + socket.localAddress() + ": " + buffer)));
        TargetGroup group = plane.elbV2Service.getTargetGroup(REGION, TG);
        group.setProtocol(targetProtocol);
        group.setAttributes(Map.of("proxy_protocol_v2.enabled", "true"));
        publish(listener(protocol, 443));

        int port = published(443).port();
        try (Socket client = "TLS".equals(protocol) ? open(trust(certificate), port)
                : tcp(port, "PROXY TCP4 192.0.2.1 192.0.2.2 40000 443\r\n")) {
            assertEquals("192.0.2.1:40000 at 192.0.2.2:443: ping",
                    ping(client, "192.0.2.1:40000 at 192.0.2.2:443: ping".length()));
        }
    }

    /**
     * Two network load balancers may use one TCP port, as each has addresses of its own on AWS. Both serve theirs, also
     * the one that does not hold the port of Floci's address, where only one can.
     */
    @Test
    void theTcpListenersOfTwoLoadBalancersOnOnePortBothServeTheirFrontends() throws Exception {
        start();
        int port = FreePorts.anyInterfacePort();
        for (String name : List.of("edge", "other")) {
            String balancer = LB.replace("edge", name);
            String arn = LISTENER.replace("edge", name);
            LoadBalancer loadBalancer = networkLoadBalancer(balancer, name);
            when(plane.elbV2Service.getLoadBalancerForListener(REGION, arn, balancer)).thenReturn(loadBalancer);
            Listener listener = listener("TCP", port);
            listener.setListenerArn(arn);
            listener.setLoadBalancerArn(balancer);
            publish(listener);

            ArgumentCaptor<Backend> backend = ArgumentCaptor.forClass(Backend.class);
            verify(networks, timeout(10_000))
                    .publishFrontend(eq(arn), eq(balancer), eq(port), any(), backend.capture());
            try (Socket client = tcp(backend.getValue().port(), "PROXY TCP4 192.0.2.1 192.0.2.2 1 " + port + "\r\n")) {
                assertEquals(ANSWER, ping(client), name);
            }
        }
    }

    /**
     * A client outside the VPC reaches an internet-facing load balancer's TLS listener at its names, as on AWS: Floci's
     * shared HTTPS port hands it the connection by server name. Without that the name is unclaimed there, so it goes to
     * Floci's API or to the configured TLS fallback, which may send it straight back.
     */
    @ParameterizedTest
    @CsvSource({"false, router.example.test", "false, edge.elb.example.test", "true, router.example.test",
            "true, edge.elb.example.test"})
    void anInternetFacingLoadBalancersTlsListenerIsReachedByNameOnTheSharedHttpsPort(boolean securityGroups,
                                                                                         String name)
            throws Exception {
        start();
        int port = FreePorts.anyInterfacePort();
        when(plane.config.tls().enabled()).thenReturn(true);
        when(plane.config.tls().httpsPort()).thenReturn(port);
        LoadBalancer balancer = plane.elbV2Service.getLoadBalancer(REGION, LB);
        balancer.setScheme("internet-facing");
        if (securityGroups) {
            balancer.setSecurityGroups(List.of("sg-1"));
        }
        int targetPort = target.actualPort();
        try (TlsProxyFixture proxy = new TlsProxyFixture(vertx, plane.config, targetPort, targetPort)) {
            plane.tlsProxyServer = proxy.server();
            publish(listener("TLS", port));
            published(port);

            SSLContext trust = trust(certificate);
            try (SSLSocket client = open(trust, port, name, "")) {
                assertEquals(Pem.parseCertificate(certificate.certificatePem()),
                        client.getSession().getPeerCertificates()[0]);
                assertEquals(ANSWER, ping(client));
            }
            removeRuntime(plane, LISTENER, port);
            assertThrows(IOException.class, () -> open(trust, port, name, "").close(),
                    "a deleted listener's name is no longer claimed");
        }
    }

    /** An internal load balancer is reached only from its VPC, so Floci's own address claims none of its names. */
    @Test
    void anInternalLoadBalancersNamesAreNotClaimedOnTheSharedHttpsPort() throws Exception {
        start();
        plane.elbV2Service.getLoadBalancer(REGION, LB).setScheme("internal");
        publish(listener("TLS", 443));
        published(443);
        verify(plane.tlsProxyServer, never()).routeServerNames(any(), any());
    }

    /** A connection that cannot reach its target is closed with the reason in the log, not silently. */
    @Test
    void aTargetThatCannotBeReachedIsNamedInAWarning() throws Exception {
        int closedPort = FreePorts.anyInterfacePort();
        start(closedPort);
        publish(listener("TLS", 443));
        Backend backend = published(443);

        List<LogRecord> records = LogCapture.capture(ElbV2DataPlane.class, () -> {
            try (SSLSocket client = open(trust(certificate), backend.port())) {
                assertEquals("", ping(client), "the connection is closed, with no answer");
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });

        String logged = records.stream().filter(record -> record.getLevel().intValue() >= Level.WARNING.intValue())
                .map(record -> record.getMessage() + Arrays.toString(record.getParameters()))
                .collect(Collectors.joining("\n"));
        assertTrue(logged.contains(LISTENER) && logged.contains("could not connect to its target")
                && logged.contains("127.0.0.1") && logged.contains(String.valueOf(closedPort)), logged);
    }

    /**
     * A certificate replaced under the same ARN is served once the listener is published again, which is how ACM's
     * re-import and renewal reach a listener: the stream is rebuilt from the material the ARN now resolves to.
     */
    @Test
    void aReplacedCertificateIsServedOnceTheListenerIsPublishedAgain() throws Exception {
        start();
        Listener listener = listener("TLS", 443);
        publish(listener);
        assertRelaysToTheTarget(trust(certificate), published(443).port());

        GeneratedCertificate after = certificate("router.example.test");
        servesTls(listener, after);
        publish(listener, 443);
        int port = published(443, timeout(10_000).times(2)).port();
        assertRelaysToTheTarget(trust(after), port);
        assertThrows(SSLHandshakeException.class, () -> open(trust(certificate), port));
    }

    /**
     * A listener with the mode {@code verify} relays only a client whose certificate leads to an authority of the
     * trust store, is not revoked and matches one of the listener's identity filters. What it takes to be admitted
     * may change while the listener's stream stays.
     */
    @Test
    void aListenerThatVerifiesItsClientsRelaysOnlyTheAdmittedOnes() throws Exception {
        ClientCertificates.Identity root = ClientCertificates.root("Clients");
        ClientCertificates.Identity admitted = ClientCertificates.client("CN=payments-1", root).sign();
        start();
        plane.trustStores = new ElbV2TrustStores(new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null,
                ACCOUNT), new RegionResolver(REGION, ACCOUNT));
        String trustStore = plane.trustStores.create(REGION, "clients", root.pem()).trustStoreArn();
        Listener listener = listener("TLS", 443);
        listener.setMutualAuthentication(new MutualAuthentication(MutualAuthentication.VERIFY, trustStore, false,
                MutualAuthentication.ON,
                List.of(new ClientCertificateIdentityFilter("subject-cn", "accept", "prefix", "payments-"))));
        publish(listener);
        int port = published(443).port();

        assertRelaysToTheTarget(ClientCertificates.context(certificate.certificatePem(), admitted), port);
        assertRelaysNothing(ClientCertificates.context(certificate.certificatePem()), port);
        assertRelaysNothing(ClientCertificates.context(certificate.certificatePem(),
                ClientCertificates.client("CN=orders-1", root).sign()), port);
        assertRelaysNothing(ClientCertificates.context(certificate.certificatePem(),
                ClientCertificates.client("CN=payments-1", ClientCertificates.root("Clients")).sign()), port);

        plane.trustStores.addRevocations(REGION, trustStore,
                List.of(ClientCertificates.revocationList(root, root, admitted.certificate())));
        assertRelaysNothing(ClientCertificates.context(certificate.certificatePem(), admitted), port);
    }

    /** The listener ends the connection without a byte from the target. */
    private static void assertRelaysNothing(SSLContext context, int port) {
        try (SSLSocket client = open(context, port)) {
            assertEquals("", ping(client));
        } catch (SocketTimeoutException open) {
            throw new AssertionError("The listener kept the connection open", open);
        } catch (Exception closed) {
            assertTrue(closed instanceof IOException, () -> "Unexpected " + closed);
        }
    }

    /** Starts the data plane and a loopback target that answers each read with "target got: " and what it read. */
    private void start() throws Exception {
        start(new NetServerOptions().setHost("127.0.0.1").setPort(0), ElbV2NetworkTlsListenerTest::echo);
    }

    private void start(NetServerOptions options, Handler<NetSocket> connected) throws Exception {
        target = vertx.createNetServer(options).connectHandler(connected);
        start(await(target.listen()).actualPort());
    }

    /**
     * Starts a data plane with frontends enabled, whose network load balancer {@link #LB} and target group
     * {@link #TG} forward to {@code targetPort} on the loopback address.
     */
    private void start(int targetPort) {
        when(networks.frontendsEnabled()).thenReturn(true);
        when(networks.selectFrontend(anyString(), anyString(), anyInt())).thenReturn(true);
        when(networks.healthProbeProxy(any(), anyString())).thenReturn(ElbV2VpcNetworkManager.BackendProxy.DIRECT);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        ElbV2MergeTestFixtures.endpointConfiguration(config, config.services());
        plane = new ElbV2DataPlane((Route53Service) null, networks);
        plane.vertx = vertx;
        plane.config = config;
        plane.elbV2Service = mock(ElbV2Service.class);
        plane.certificateResolver = mock(CertificateReferenceResolver.class);
        plane.tlsProxyServer = mock(TlsProxyServer.class);
        plane.healthChecker = mock(ElbV2HealthChecker.class);
        when(plane.healthChecker.isHealthy(anyString(), any(), anyInt())).thenReturn(true);
        plane.drains = new ElbV2TargetDrains(vertx);
        TargetGroup group = new TargetGroup();
        group.setTargetGroupArn(TG);
        group.setTargetType("ip");
        group.setPort(targetPort);
        group.setProtocol("TCP");
        TargetDescription description = new TargetDescription();
        description.setId("127.0.0.1");
        description.setPort(targetPort);
        group.setTargets(List.of(description));
        when(plane.elbV2Service.getTargetGroup(REGION, TG)).thenReturn(group);
        LoadBalancer balancer = networkLoadBalancer(LB, "edge");
        when(plane.elbV2Service.getLoadBalancerForListener(REGION, LISTENER, LB)).thenReturn(balancer);
        when(plane.elbV2Service.getLoadBalancer(REGION, LB)).thenReturn(balancer);
        plane.init();
    }

    private static void echo(NetSocket socket) {
        socket.handler(buffer -> socket.write(Buffer.buffer("target got: ").appendBuffer(buffer)));
    }

    /** A target's options, with TLS and {@code certificate} where its group's protocol is TLS. */
    private static NetServerOptions loopback(String protocol, GeneratedCertificate certificate) {
        return new NetServerOptions().setHost("127.0.0.1").setPort(0).setSsl("TLS".equals(protocol))
                .setKeyCertOptions(new PemKeyCertOptions().addCertValue(Buffer.buffer(certificate.certificatePem()))
                        .addKeyValue(Buffer.buffer(certificate.privateKeyPem())));
    }

    private static LoadBalancer networkLoadBalancer(String arn, String name) {
        LoadBalancer balancer = new LoadBalancer();
        balancer.setLoadBalancerArn(arn);
        balancer.setType("network");
        balancer.setDnsName(name + ".elb.example.test");
        return balancer;
    }

    /** A listener of {@link #LB}; one with the protocol TLS has {@link #certificate}. */
    private Listener listener(String protocol, int port) {
        Listener listener = new Listener();
        listener.setListenerArn(LISTENER);
        listener.setLoadBalancerArn(LB);
        listener.setPort(port);
        listener.setProtocol(protocol);
        if ("TLS".equals(protocol)) {
            servesTls(listener, certificate);
        }
        return listener;
    }

    /** Makes {@code listener} a TLS listener whose default certificate resolves to {@code certificate}. */
    private void servesTls(Listener listener, GeneratedCertificate certificate) {
        listener.setProtocol("TLS");
        listener.setDefaultCertificate("arn:aws:acm:" + REGION + ":" + ACCOUNT + ":certificate/edge");
        when(plane.certificateResolver.publishedMaterial(LISTENER, REGION, listener.getDefaultCertificate()))
                .thenReturn(new CertificateMaterial(listener.getDefaultCertificate(),
                        certificate.certificatePem(), certificate.privateKeyPem(), null));
    }

    private void publish(Listener listener) {
        publish(listener, null);
    }

    /** Publishes {@code listener}, which had {@code previousPort}, with a rule that forwards to {@link #TG}. */
    private void publish(Listener listener, Integer previousPort) {
        Action forward = new Action();
        forward.setType("forward");
        forward.setTargetGroupArn(TG);
        Rule rule = new Rule();
        rule.setPriority("default");
        rule.setActions(List.of(forward));
        publishRuntime(plane, listener, REGION, previousPort, List.of(rule));
    }

    /** The backend that {@link #LISTENER} gets for its frontends, published once. */
    private Backend published(int port) {
        return published(port, timeout(10_000));
    }

    /** The last backend of {@link #LISTENER}, published as often as {@code times} asks. */
    private Backend published(int port, VerificationMode times) {
        ArgumentCaptor<Backend> backend = ArgumentCaptor.forClass(Backend.class);
        verify(networks, times).publishFrontend(eq(LISTENER), eq(LB), eq(port), any(), backend.capture());
        return backend.getValue();
    }

    private static void assertRelaysToTheTarget(SSLContext trust, int port) throws Exception {
        try (SSLSocket client = open(trust, port)) {
            // The listener has no ALPN policy, so a client offering h2 and http/1.1 is given neither: it speaks 1.1.
            assertEquals("", client.getApplicationProtocol());
            assertEquals(ANSWER, ping(client));
        }
    }

    /** The name of the last frontend selection change made for {@link #LISTENER}: selectFrontend or forgetFrontend. */
    private String lastFrontendChange() {
        String last = null;
        for (Invocation invocation : Mockito.mockingDetails(networks).getInvocations()) {
            String name = invocation.getMethod().getName();
            if (Set.of("selectFrontend", "forgetFrontend").contains(name)
                    && LISTENER.equals(invocation.getArgument(0))) {
                last = name;
            }
        }
        return last;
    }

    private static String ping(Socket client) throws IOException {
        return ping(client, ANSWER.length());
    }

    /** What {@code client} gets for "ping": {@code length} bytes, or fewer where the connection ends before. */
    private static String ping(Socket client, int length) throws IOException {
        client.getOutputStream().write("ping".getBytes(StandardCharsets.US_ASCII));
        return new String(client.getInputStream().readNBytes(length), StandardCharsets.US_ASCII);
    }

    /** A connection to {@code port} that has sent {@code preface}. */
    private static Socket tcp(int port, String preface) throws IOException {
        Socket tcp = new Socket();
        tcp.connect(new InetSocketAddress("127.0.0.1", port), 2000);
        tcp.setSoTimeout(5000);
        tcp.getOutputStream().write(preface.getBytes(StandardCharsets.US_ASCII));
        return tcp;
    }

    private static SSLSocket open(SSLContext context, int port) throws Exception {
        return open(context, port, "router.example.test", "PROXY TCP4 192.0.2.1 192.0.2.2 40000 443\r\n");
    }

    private static SSLSocket open(SSLContext context, int port, String name, String preface) throws Exception {
        SSLSocket tls = (SSLSocket) context.getSocketFactory().createSocket(tcp(port, preface), name, port, true);
        try {
            SSLParameters parameters = tls.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(parameters);
            tls.startHandshake();
            return tls;
        } catch (Exception failure) {
            tls.close();
            throw failure;
        }
    }

    private static GeneratedCertificate certificate(String name, String... others) {
        return new CertificateGenerator().generateSelfSignedCertificate(name, List.of(others), KeyAlgorithm.RSA_2048);
    }

    private static SSLContext trust(GeneratedCertificate certificate) throws Exception {
        return TlsTrust.trusting(Pem.parseCertificate(certificate.certificatePem()));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }
}
