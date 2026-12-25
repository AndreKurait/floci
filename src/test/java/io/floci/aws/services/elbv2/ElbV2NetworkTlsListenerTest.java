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
import io.floci.aws.testutil.FreePorts;
import io.floci.aws.testutil.LogCapture;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.PemKeyCertOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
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
class ElbV2NetworkTlsListenerTest {
    private static final String REGION = "us-west-2";
    private static final String ACCOUNT = "111111111111";
    private static final String LB = "arn:aws:elasticloadbalancing:" + REGION + ":" + ACCOUNT
            + ":loadbalancer/net/edge/1";
    private static final String LISTENER = "arn:aws:elasticloadbalancing:" + REGION + ":" + ACCOUNT
            + ":listener/net/edge/1/2";
    private static final String TG = "arn:aws:elasticloadbalancing:" + REGION + ":" + ACCOUNT
            + ":targetgroup/edge-tg/3";

    /** A TLS target group's target speaks only TLS, with a certificate that nobody trusts, and AWS does not check it. */
    @ParameterizedTest
    @ValueSource(strings = {"TCP", "TLS"})
    @Timeout(40)
    void terminatesTlsWithTheListenersCertificateAndRelaysTheBytesToTheTarget(String targetProtocol) throws Exception {
        Vertx vertx = Vertx.vertx();
        GeneratedCertificate certificate = new CertificateGenerator().generateSelfSignedCertificate(
                "router.example.test", List.of(), KeyAlgorithm.RSA_2048);
        GeneratedCertificate ofTheTarget = new CertificateGenerator().generateSelfSignedCertificate(
                "target.example.test", List.of(), KeyAlgorithm.RSA_2048);
        NetServer target = vertx.createNetServer(new NetServerOptions().setHost("127.0.0.1").setPort(0)
                        .setSsl("TLS".equals(targetProtocol)).setKeyCertOptions(new PemKeyCertOptions()
                                .addCertValue(Buffer.buffer(ofTheTarget.certificatePem()))
                                .addKeyValue(Buffer.buffer(ofTheTarget.privateKeyPem()))))
                .connectHandler(socket -> socket.handler(buffer ->
                        socket.write(Buffer.buffer("target got: ").appendBuffer(buffer))));
        int targetPort = target.listen().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS).actualPort();

        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        when(networks.frontendsEnabled()).thenReturn(true);
        when(networks.selectFrontend(anyString(), anyString(), anyInt())).thenReturn(true);
        when(networks.healthProbeProxy(any(), anyString())).thenReturn(ElbV2VpcNetworkManager.BackendProxy.DIRECT);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        ElbV2MergeTestFixtures.endpointConfiguration(config, config.services());
        ElbV2DataPlane plane = new ElbV2DataPlane((Route53Service) null, networks);
        plane.vertx = vertx;
        plane.config = config;
        plane.elbV2Service = mock(ElbV2Service.class);
        plane.certificateResolver = mock(CertificateReferenceResolver.class);
        plane.healthChecker = mock(ElbV2HealthChecker.class);
        when(plane.healthChecker.isHealthy(anyString(), any(), anyInt())).thenReturn(true);
        plane.init();
        try {
            TargetGroup group = new TargetGroup();
            group.setTargetGroupArn(TG);
            group.setTargetType("ip");
            group.setPort(targetPort);
            group.setProtocol(targetProtocol);
            TargetDescription description = new TargetDescription();
            description.setId("127.0.0.1");
            description.setPort(targetPort);
            group.setTargets(List.of(description));
            when(plane.elbV2Service.getTargetGroup(REGION, TG)).thenReturn(group);
            LoadBalancer balancer = new LoadBalancer();
            balancer.setLoadBalancerArn(LB);
            balancer.setType("network");
            balancer.setDnsName("edge.elb.example.test");
            Listener listener = new Listener();
            listener.setListenerArn(LISTENER);
            listener.setLoadBalancerArn(LB);
            listener.setPort(443);
            listener.setProtocol("TLS");
            listener.setDefaultCertificate("arn:aws:acm:" + REGION + ":" + ACCOUNT + ":certificate/edge");
            when(plane.elbV2Service.getLoadBalancerForListener(REGION, LISTENER, LB)).thenReturn(balancer);
            when(plane.certificateResolver.publishedMaterial(LISTENER, REGION, listener.getDefaultCertificate()))
                    .thenReturn(new CertificateMaterial(listener.getDefaultCertificate(),
                            certificate.certificatePem(), certificate.privateKeyPem(), null));
            Action forward = new Action();
            forward.setType("forward");
            forward.setTargetGroupArn(TG);
            Rule rule = new Rule();
            rule.setPriority("default");
            rule.setActions(List.of(forward));

            publishRuntime(plane, listener, REGION, null, List.of(rule));

            ArgumentCaptor<Backend> backend = ArgumentCaptor.forClass(Backend.class);
            verify(networks, timeout(10_000)).publishFrontend(eq(LISTENER), eq(LB), eq(443), any(), backend.capture());
            assertEquals(true, backend.getValue().tls());

            SSLContext trust = trust(certificate);
            try (SSLSocket client = open(trust, backend.getValue().port())) {
                // The certificate served is the one the listener's CertificateArn resolves to, for the name it covers.
                assertEquals(Pem.parseCertificate(certificate.certificatePem()),
                        client.getSession().getPeerCertificates()[0]);
                client.getOutputStream().write("ping".getBytes(StandardCharsets.US_ASCII));
                byte[] answer = new byte["target got: ping".length()];
                new DataInputStream(client.getInputStream()).readFully(answer);
                assertEquals("target got: ping", new String(answer, StandardCharsets.US_ASCII));
            }
            // A client that does not trust the listener's certificate cannot connect: the listener does present it.
            assertThrows(SSLHandshakeException.class, () -> open(trust(new CertificateGenerator()
                    .generateSelfSignedCertificate("other.example.test", List.of(), KeyAlgorithm.RSA_2048)),
                    backend.getValue().port()));
            // A plain TCP client does not reach the target: the listener only speaks TLS.
            try (Socket plain = new Socket()) {
                plain.connect(new InetSocketAddress("127.0.0.1", backend.getValue().port()), 2000);
                plain.setSoTimeout(2000);
                plain.getOutputStream().write(("PROXY TCP4 192.0.2.1 192.0.2.2 1 443\r\nping").getBytes(StandardCharsets.US_ASCII));
                String received = "";
                try {
                    received = new String(plain.getInputStream().readNBytes(16), StandardCharsets.US_ASCII);
                } catch (SocketTimeoutException silent) {
                    // The listener waits for a TLS handshake and sends nothing.
                }
                assertEquals(false, received.contains("target got"));
            }

            removeRuntime(plane, LISTENER, 443);
            verify(networks, timeout(10_000)).withdrawFrontend(eq(LISTENER), any());
        } finally {
            plane.shutdown();
            target.close();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * Pin (exposure-reviewer, fork #1740): ModifyListener from TCP to TLS on a network load balancer whose TLS is not
     * live on Floci's address keeps the TLS stream it starts. The TCP binding it replaces is dropped first; dropping
     * it after the TLS publication forgot the frontend selection and closed the owned listener under the same ARN.
     * Fails before the fix: the TLS stream is closed, so no client reaches the target, and the last frontend change
     * for the listener is a forget.
     */
    @Test
    @Timeout(40)
    void aTcpListenerModifiedToTlsKeepsTheTlsStreamAndItsFrontend() throws Exception {
        Vertx vertx = Vertx.vertx();
        GeneratedCertificate certificate = new CertificateGenerator().generateSelfSignedCertificate(
                "router.example.test", List.of(), KeyAlgorithm.RSA_2048);
        NetServer target = echoTarget(vertx);
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        ElbV2DataPlane plane = plane(vertx, networks, target.actualPort());
        try {
            int port = FreePorts.anyInterfacePort();
            Listener listener = new Listener();
            listener.setListenerArn(LISTENER);
            listener.setLoadBalancerArn(LB);
            listener.setPort(port);
            listener.setProtocol("TCP");
            publishRuntime(plane, listener, REGION, null, List.of(forwardRule()));
            verify(networks, timeout(10_000)).publishFrontend(eq(LISTENER), eq(LB), eq(port), any(), any());

            servesTls(plane, listener, certificate);
            publishRuntime(plane, listener, REGION, port, List.of(forwardRule()));

            ArgumentCaptor<Backend> backend = ArgumentCaptor.forClass(Backend.class);
            verify(networks, timeout(10_000).atLeast(2)).publishFrontend(eq(LISTENER), eq(LB), eq(port), any(),
                    backend.capture());
            Backend tls = backend.getAllValues().getLast();
            assertTrue(tls.tls(), "the frontend's last backend is the TLS stream");
            assertRelaysToTheTarget(trust(certificate), tls.port());
            verify(networks, atLeastOnce()).selectFrontend(LISTENER, LB, port);
            assertEquals("selectFrontend", lastFrontendChange(networks), "the TLS listener's frontend stays selected");
        } finally {
            plane.shutdown();
            target.close();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * Pin (exposure-reviewer, fork #1740): a network TLS listener's stream whose frontend publication fails starts
     * again after the retry delay, as an owned listener on Floci's address does. Fails without the TLS branch of the
     * retry: the listener has no binding on Floci's address, so nothing starts its stream again and the frontend is
     * published once.
     */
    @Test
    @Timeout(40)
    void aNetworkTlsStreamWhoseFrontendPublicationFailsStartsAgain() throws Exception {
        Vertx vertx = Vertx.vertx();
        GeneratedCertificate certificate = new CertificateGenerator().generateSelfSignedCertificate(
                "router.example.test", List.of(), KeyAlgorithm.RSA_2048);
        NetServer target = echoTarget(vertx);
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        doThrow(new IllegalStateException("the frontend is not ready")).doNothing()
                .when(networks).publishFrontend(eq(LISTENER), eq(LB), eq(443), any(), any());
        ElbV2DataPlane plane = plane(vertx, networks, target.actualPort());
        try {
            Listener listener = new Listener();
            listener.setListenerArn(LISTENER);
            listener.setLoadBalancerArn(LB);
            listener.setPort(443);
            servesTls(plane, listener, certificate);
            publishRuntime(plane, listener, REGION, null, List.of(forwardRule()));

            ArgumentCaptor<Backend> backend = ArgumentCaptor.forClass(Backend.class);
            verify(networks, timeout(10_000).times(2)).publishFrontend(eq(LISTENER), eq(LB), eq(443), any(),
                    backend.capture());
            verify(networks, timeout(10_000)).withdrawFrontend(eq(LISTENER), any());
            Backend retried = backend.getAllValues().getLast();
            assertTrue(retried.tls(), "the retried backend is the TLS stream");
            assertRelaysToTheTarget(trust(certificate), retried.port());
        } finally {
            plane.shutdown();
            target.close();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * A network load balancer reaches its ip targets through its own namespace, not from Floci's process, whichever
     * protocol its listener speaks and whether or not it has security groups, as this one has none: a listener that
     * dialled from outside it found no route to a VPC address, and its client saw the connection close.
     */
    @Test
    @Timeout(40)
    void aTlsListenerReachesItsIpTargetThroughItsLoadBalancersNamespace() throws Exception {
        Vertx vertx = Vertx.vertx();
        GeneratedCertificate certificate = new CertificateGenerator().generateSelfSignedCertificate(
                "router.example.test", List.of(), KeyAlgorithm.RSA_2048);
        NetServer target = echoTarget(vertx);
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        ElbV2DataPlane plane = plane(vertx, networks, target.actualPort());
        try {
            Listener listener = new Listener();
            listener.setListenerArn(LISTENER);
            listener.setLoadBalancerArn(LB);
            listener.setPort(443);
            servesTls(plane, listener, certificate);
            publishRuntime(plane, listener, REGION, null, List.of(forwardRule()));

            ArgumentCaptor<Backend> backend = ArgumentCaptor.forClass(Backend.class);
            verify(networks, timeout(10_000)).publishFrontend(eq(LISTENER), eq(LB), eq(443), any(), backend.capture());
            assertRelaysToTheTarget(trust(certificate), backend.getValue().port());

            verify(networks).healthProbeProxy(any(), eq(LB));
        } finally {
            plane.shutdown();
            target.close();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * An instance target is reached like an ip target, from the load balancer's nodes at the instance's address in the
     * VPC. From Floci's own address, a rule of the instance that admits a range of addresses let nothing through.
     */
    @Test
    @Timeout(40)
    void aTcpListenerReachesItsInstanceTargetThroughItsLoadBalancersNamespace() throws Exception {
        Vertx vertx = Vertx.vertx();
        NetServer target = echoTarget(vertx);
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        ElbV2DataPlane plane = plane(vertx, networks, target.actualPort());
        try {
            TargetGroup group = plane.elbV2Service.getTargetGroup(REGION, TG);
            group.setTargetType("instance");
            group.getTargets().getFirst().setId("i-0123456789abcdef0");
            Instance instance = new Instance();
            instance.setContainerBridgeIp("127.0.0.1");
            plane.ec2Service = mock(Ec2Service.class);
            when(plane.ec2Service.findInstanceById(AwsArnUtils.parse(TG).accountId(), "i-0123456789abcdef0"))
                    .thenReturn(instance);
            Listener listener = new Listener();
            listener.setListenerArn(LISTENER);
            listener.setLoadBalancerArn(LB);
            listener.setPort(443);
            listener.setProtocol("TCP");
            publishRuntime(plane, listener, REGION, null, List.of(forwardRule()));

            ArgumentCaptor<Backend> backend = ArgumentCaptor.forClass(Backend.class);
            verify(networks, timeout(10_000)).publishFrontend(eq(LISTENER), eq(LB), eq(443), any(), backend.capture());
            try (Socket client = new Socket()) {
                client.connect(new InetSocketAddress("127.0.0.1", backend.getValue().port()), 2000);
                client.setSoTimeout(5000);
                client.getOutputStream().write("PROXY TCP4 192.0.2.1 192.0.2.2 1 443\r\nping"
                        .getBytes(StandardCharsets.US_ASCII));
                assertEquals("target got: ping",
                        new String(client.getInputStream().readNBytes(16), StandardCharsets.US_ASCII));
            }
            verify(networks).healthProbeProxy(group, LB);
        } finally {
            plane.shutdown();
            target.close();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * The relay in a target's namespace takes a caller's connection before the target's security groups decide on it.
     * One that they refuse is not made again from the node, whose address they may admit.
     */
    @Test
    @Timeout(40)
    void aCallerThatTheTargetsGroupsRefuseIsNotConnectedFromTheNode() throws Exception {
        Vertx vertx = Vertx.vertx();
        NetServer relay = vertx.createNetServer(new NetServerOptions().setHost("127.0.0.1").setPort(CallerRelay.PORT))
                .connectHandler(socket -> socket.handler(opening -> socket.close()));
        relay.listen().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        try {
            assertEquals("", answerOfATlsTarget(vertx, networks, false));
            verify(networks, never()).startCallerRelay(any());
        } finally {
            relay.close();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /** Where no relay starts, the target sees the node, so its groups have to admit the caller before that. */
    @ParameterizedTest
    @CsvSource({"true, target got: ping", "false, ''"})
    @Timeout(40)
    void withoutARelayTheNodeConnectsForACallerThatTheTargetsGroupsAdmit(boolean admitted, String answer)
            throws Exception {
        Vertx vertx = Vertx.vertx();
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        doThrow(new IllegalStateException("no relay")).when(networks).startCallerRelay(any());
        try {
            assertEquals(answer, answerOfATlsTarget(vertx, networks, admitted));
            verify(networks).startCallerRelay(any());
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * What a client gets for "ping" from a TLS target that keeps its callers' addresses and that the node could reach.
     * Without an answer, checks that nothing connected to the target.
     */
    private static String answerOfATlsTarget(Vertx vertx, ElbV2VpcNetworkManager networks, boolean admitsCaller)
            throws Exception {
        GeneratedCertificate certificate = new CertificateGenerator().generateSelfSignedCertificate(
                "router.example.test", List.of(), KeyAlgorithm.RSA_2048);
        AtomicInteger connections = new AtomicInteger();
        NetServer target = vertx.createNetServer(new NetServerOptions().setHost("127.0.0.1").setPort(0).setSsl(true)
                        .setKeyCertOptions(new PemKeyCertOptions()
                                .addCertValue(Buffer.buffer(certificate.certificatePem()))
                                .addKeyValue(Buffer.buffer(certificate.privateKeyPem()))))
                .connectHandler(socket -> {
                    connections.incrementAndGet();
                    socket.handler(buffer -> socket.write(Buffer.buffer("target got: ").appendBuffer(buffer)));
                });
        target.listen().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        when(networks.callerTarget(eq(LB), any(), eq("192.0.2.1"), eq("192.0.2.2"), eq("127.0.0.1"), anyInt()))
                .thenReturn(Optional.of(
                        new CallerTarget(new Namespace("helper", "127.0.0.1"), true, false, admitsCaller)));
        ElbV2DataPlane plane = plane(vertx, networks, target.actualPort());
        try {
            plane.elbV2Service.getTargetGroup(REGION, TG).setProtocol("TLS");
            Listener listener = new Listener();
            listener.setListenerArn(LISTENER);
            listener.setLoadBalancerArn(LB);
            listener.setPort(443);
            servesTls(plane, listener, certificate);
            publishRuntime(plane, listener, REGION, null, List.of(forwardRule()));

            ArgumentCaptor<Backend> backend = ArgumentCaptor.forClass(Backend.class);
            verify(networks, timeout(10_000)).publishFrontend(eq(LISTENER), eq(LB), eq(443), any(), backend.capture());
            try (SSLSocket client = open(trust(certificate), backend.getValue().port())) {
                client.getOutputStream().write("ping".getBytes(StandardCharsets.US_ASCII));
                String answer = new String(client.getInputStream().readNBytes("target got: ping".length()),
                        StandardCharsets.US_ASCII);
                assertEquals(answer.isEmpty() ? 0 : 1, connections.get());
                return answer;
            }
        } finally {
            plane.shutdown();
            target.close();
        }
    }

    /**
     * With proxy protocol version 2 a connection to a target begins with the addresses of the client and of the listener,
     * before the client's bytes and before the TLS of a TLS target group. This target takes no connection without them.
     */
    @ParameterizedTest
    @CsvSource({"TCP, TCP", "TLS, TCP", "TLS, TLS"})
    @Timeout(40)
    void aTargetThatReadsTheProxyProtocolLearnsWhoseConnectionItGets(String protocol, String targetProtocol)
            throws Exception {
        Vertx vertx = Vertx.vertx();
        GeneratedCertificate certificate = new CertificateGenerator().generateSelfSignedCertificate(
                "router.example.test", List.of(), KeyAlgorithm.RSA_2048);
        NetServer target = vertx.createNetServer(new NetServerOptions().setHost("127.0.0.1").setPort(0)
                        .setUseProxyProtocol(true).setSsl("TLS".equals(targetProtocol))
                        .setKeyCertOptions(new PemKeyCertOptions().addCertValue(Buffer.buffer(certificate.certificatePem()))
                                .addKeyValue(Buffer.buffer(certificate.privateKeyPem()))))
                .connectHandler(socket -> socket.handler(buffer -> socket.write(
                        socket.remoteAddress() + " at " + socket.localAddress() + ": " + buffer)));
        target.listen().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        ElbV2DataPlane plane = plane(vertx, networks, target.actualPort());
        try {
            TargetGroup group = plane.elbV2Service.getTargetGroup(REGION, TG);
            group.setProtocol(targetProtocol);
            group.setAttributes(Map.of("proxy_protocol_v2.enabled", "true"));
            Listener listener = new Listener();
            listener.setListenerArn(LISTENER);
            listener.setLoadBalancerArn(LB);
            listener.setPort(443);
            listener.setProtocol(protocol);
            if ("TLS".equals(protocol)) {
                servesTls(plane, listener, certificate);
            }
            publishRuntime(plane, listener, REGION, null, List.of(forwardRule()));

            ArgumentCaptor<Backend> backend = ArgumentCaptor.forClass(Backend.class);
            verify(networks, timeout(10_000)).publishFrontend(eq(LISTENER), eq(LB), eq(443), any(), backend.capture());
            try (Socket client = "TLS".equals(protocol) ? open(trust(certificate), backend.getValue().port())
                    : new Socket("127.0.0.1", backend.getValue().port())) {
                client.setSoTimeout(5000);
                client.getOutputStream().write((("TLS".equals(protocol) ? ""
                        : "PROXY TCP4 192.0.2.1 192.0.2.2 40000 443\r\n") + "ping").getBytes(StandardCharsets.US_ASCII));
                String expected = "192.0.2.1:40000 at 192.0.2.2:443: ping";
                assertEquals(expected, new String(client.getInputStream().readNBytes(expected.length()),
                        StandardCharsets.US_ASCII));
            }
        } finally {
            plane.shutdown();
            target.close();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * Two network load balancers may use one TCP port, as each has addresses of its own on AWS. Both serve theirs, also
     * the one that does not hold the port of Floci's address, where only one can.
     */
    @Test
    @Timeout(40)
    void theTcpListenersOfTwoLoadBalancersOnOnePortBothServeTheirFrontends() throws Exception {
        Vertx vertx = Vertx.vertx();
        NetServer target = echoTarget(vertx);
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        ElbV2DataPlane plane = plane(vertx, networks, target.actualPort());
        int port = FreePorts.anyInterfacePort();
        try {
            for (String name : List.of("edge", "other")) {
                String balancer = LB.replace("edge", name);
                String arn = LISTENER.replace("edge", name);
                LoadBalancer loadBalancer = new LoadBalancer();
                loadBalancer.setLoadBalancerArn(balancer);
                loadBalancer.setType("network");
                loadBalancer.setDnsName(name + ".elb.example.test");
                when(plane.elbV2Service.getLoadBalancerForListener(REGION, arn, balancer)).thenReturn(loadBalancer);
                Listener listener = new Listener();
                listener.setListenerArn(arn);
                listener.setLoadBalancerArn(balancer);
                listener.setPort(port);
                listener.setProtocol("TCP");
                publishRuntime(plane, listener, REGION, null, List.of(forwardRule()));

                ArgumentCaptor<Backend> backend = ArgumentCaptor.forClass(Backend.class);
                verify(networks, timeout(10_000)).publishFrontend(eq(arn), eq(balancer), eq(port), any(), backend.capture());
                try (Socket client = new Socket()) {
                    client.connect(new InetSocketAddress("127.0.0.1", backend.getValue().port()), 2000);
                    client.setSoTimeout(5000);
                    client.getOutputStream().write(("PROXY TCP4 192.0.2.1 192.0.2.2 1 " + port + "\r\nping")
                            .getBytes(StandardCharsets.US_ASCII));
                    assertEquals("target got: ping", new String(client.getInputStream().readNBytes(16),
                            StandardCharsets.US_ASCII), name);
                }
            }
        } finally {
            plane.shutdown();
            target.close();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * A client outside the VPC reaches an internet-facing load balancer's TLS listener at its names, as on AWS: Floci's
     * shared HTTPS port hands it the connection by server name. Without that the name is unclaimed there, so it goes to
     * Floci's API or to the configured TLS fallback, which may send it straight back.
     */
    @ParameterizedTest
    @Timeout(40)
    @CsvSource({"false, router.example.test", "false, edge.elb.example.test", "true, router.example.test",
            "true, edge.elb.example.test"})
    void anInternetFacingLoadBalancersTlsListenerIsReachedByNameOnTheSharedHttpsPort(boolean securityGroups, String name)
            throws Exception {
        Vertx vertx = Vertx.vertx();
        GeneratedCertificate certificate = new CertificateGenerator().generateSelfSignedCertificate(
                "router.example.test", List.of("edge.elb.example.test"), KeyAlgorithm.RSA_2048);
        NetServer target = echoTarget(vertx);
        int port = FreePorts.anyInterfacePort();
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        ElbV2DataPlane plane = plane(vertx, networks, target.actualPort());
        when(plane.config.tls().enabled()).thenReturn(true);
        when(plane.config.tls().httpsPort()).thenReturn(port);
        LoadBalancer balancer = plane.elbV2Service.getLoadBalancer(REGION, LB);
        balancer.setScheme("internet-facing");
        if (securityGroups) {
            balancer.setSecurityGroups(List.of("sg-1"));
        }
        try (TlsProxyFixture proxy = new TlsProxyFixture(vertx, plane.config, target.actualPort(), target.actualPort())) {
            plane.tlsProxyServer = proxy.server();
            Listener listener = new Listener();
            listener.setListenerArn(LISTENER);
            listener.setLoadBalancerArn(LB);
            listener.setPort(port);
            servesTls(plane, listener, certificate);
            publishRuntime(plane, listener, REGION, null, List.of(forwardRule()));
            verify(networks, timeout(10_000)).publishFrontend(eq(LISTENER), eq(LB), eq(port), any(), any());

            SSLContext trust = trust(certificate);
            try (SSLSocket client = open(trust, port, name, "")) {
                assertEquals(Pem.parseCertificate(certificate.certificatePem()),
                        client.getSession().getPeerCertificates()[0]);
                client.getOutputStream().write("ping".getBytes(StandardCharsets.US_ASCII));
                assertEquals("target got: ping", new String(client.getInputStream().readNBytes(16),
                        StandardCharsets.US_ASCII));
            }
            removeRuntime(plane, LISTENER, port);
            assertThrows(IOException.class, () -> open(trust, port, name, "").close(),
                    "a deleted listener's name is no longer claimed");
        } finally {
            plane.shutdown();
            target.close();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /** An internal load balancer is reached only from its VPC, so Floci's own address claims none of its names. */
    @Test
    @Timeout(40)
    void anInternalLoadBalancersNamesAreNotClaimedOnTheSharedHttpsPort() throws Exception {
        Vertx vertx = Vertx.vertx();
        NetServer target = echoTarget(vertx);
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        ElbV2DataPlane plane = plane(vertx, networks, target.actualPort());
        plane.elbV2Service.getLoadBalancer(REGION, LB).setScheme("internal");
        try {
            Listener listener = new Listener();
            listener.setListenerArn(LISTENER);
            listener.setLoadBalancerArn(LB);
            listener.setPort(443);
            servesTls(plane, listener, new CertificateGenerator().generateSelfSignedCertificate(
                    "router.example.test", List.of(), KeyAlgorithm.RSA_2048));
            publishRuntime(plane, listener, REGION, null, List.of(forwardRule()));
            verify(networks, timeout(10_000)).publishFrontend(eq(LISTENER), eq(LB), eq(443), any(), any());
            verify(plane.tlsProxyServer, never()).routeServerNames(any(), any());
        } finally {
            plane.shutdown();
            target.close();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /** A connection that cannot reach its target is closed with the reason in the log, not silently. */
    @Test
    @Timeout(40)
    void aTargetThatCannotBeReachedIsNamedInAWarning() throws Exception {
        Vertx vertx = Vertx.vertx();
        GeneratedCertificate certificate = new CertificateGenerator().generateSelfSignedCertificate(
                "router.example.test", List.of(), KeyAlgorithm.RSA_2048);
        int closedPort = FreePorts.anyInterfacePort();
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        ElbV2DataPlane plane = plane(vertx, networks, closedPort);
        try {
            Listener listener = new Listener();
            listener.setListenerArn(LISTENER);
            listener.setLoadBalancerArn(LB);
            listener.setPort(443);
            servesTls(plane, listener, certificate);
            publishRuntime(plane, listener, REGION, null, List.of(forwardRule()));
            ArgumentCaptor<Backend> backend = ArgumentCaptor.forClass(Backend.class);
            verify(networks, timeout(10_000)).publishFrontend(eq(LISTENER), eq(LB), eq(443), any(), backend.capture());

            List<LogRecord> records = LogCapture.capture(ElbV2DataPlane.class, () -> {
                try (SSLSocket client = open(trust(certificate), backend.getValue().port())) {
                    client.getOutputStream().write("ping".getBytes(StandardCharsets.US_ASCII));
                    assertEquals(-1, client.getInputStream().read(), "the connection is closed, with no answer");
                } catch (Exception failure) {
                    throw new IllegalStateException(failure);
                }
            });

            String logged = records.stream().filter(record -> record.getLevel().intValue() >= Level.WARNING.intValue())
                    .map(record -> record.getMessage() + Arrays.toString(record.getParameters()))
                    .collect(Collectors.joining("\n"));
            assertTrue(logged.contains(LISTENER) && logged.contains("could not connect to its target")
                    && logged.contains("127.0.0.1") && logged.contains(String.valueOf(closedPort)), logged);
        } finally {
            plane.shutdown();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * A certificate replaced under the same ARN is served once the listener is published again, which is how ACM's
     * re-import and renewal reach a listener: the stream is rebuilt from the material the ARN now resolves to.
     */
    @Test
    @Timeout(40)
    void aReplacedCertificateIsServedOnceTheListenerIsPublishedAgain() throws Exception {
        Vertx vertx = Vertx.vertx();
        CertificateGenerator generator = new CertificateGenerator();
        GeneratedCertificate before = generator.generateSelfSignedCertificate(
                "router.example.test", List.of(), KeyAlgorithm.RSA_2048);
        GeneratedCertificate after = generator.generateSelfSignedCertificate(
                "router.example.test", List.of(), KeyAlgorithm.RSA_2048);
        NetServer target = echoTarget(vertx);
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        ElbV2DataPlane plane = plane(vertx, networks, target.actualPort());
        try {
            Listener listener = new Listener();
            listener.setListenerArn(LISTENER);
            listener.setLoadBalancerArn(LB);
            listener.setPort(443);
            servesTls(plane, listener, before);
            publishRuntime(plane, listener, REGION, null, List.of(forwardRule()));
            ArgumentCaptor<Backend> first = ArgumentCaptor.forClass(Backend.class);
            verify(networks, timeout(10_000)).publishFrontend(eq(LISTENER), eq(LB), eq(443), any(), first.capture());
            assertRelaysToTheTarget(trust(before), first.getValue().port());

            servesTls(plane, listener, after);
            publishRuntime(plane, listener, REGION, 443, List.of(forwardRule()));
            ArgumentCaptor<Backend> second = ArgumentCaptor.forClass(Backend.class);
            verify(networks, timeout(10_000).times(2)).publishFrontend(eq(LISTENER), eq(LB), eq(443), any(),
                    second.capture());
            int port = second.getAllValues().getLast().port();
            assertRelaysToTheTarget(trust(after), port);
            assertThrows(SSLHandshakeException.class, () -> open(trust(before), port));
        } finally {
            plane.shutdown();
            target.close();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /**
     * A listener with the mode {@code verify} relays only a client whose certificate leads to an authority of the
     * trust store, is not revoked and matches one of the listener's identity filters. What it takes to be admitted
     * may change while the listener's stream stays.
     */
    @Test
    @Timeout(40)
    void aListenerThatVerifiesItsClientsRelaysOnlyTheAdmittedOnes() throws Exception {
        Vertx vertx = Vertx.vertx();
        GeneratedCertificate certificate = new CertificateGenerator().generateSelfSignedCertificate(
                "router.example.test", List.of(), KeyAlgorithm.RSA_2048);
        ClientCertificates.Identity root = ClientCertificates.root("Clients");
        ClientCertificates.Identity admitted = ClientCertificates.client("CN=payments-1", root).sign();
        NetServer target = echoTarget(vertx);
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        ElbV2DataPlane plane = plane(vertx, networks, target.actualPort());
        plane.trustStores = new ElbV2TrustStores(new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT),
                new RegionResolver(REGION, ACCOUNT));
        String trustStore = plane.trustStores.create(REGION, "clients", root.pem()).trustStoreArn();
        try {
            Listener listener = new Listener();
            listener.setListenerArn(LISTENER);
            listener.setLoadBalancerArn(LB);
            listener.setPort(443);
            servesTls(plane, listener, certificate);
            listener.setMutualAuthentication(new MutualAuthentication(MutualAuthentication.VERIFY, trustStore, false,
                    MutualAuthentication.ON,
                    List.of(new ClientCertificateIdentityFilter("subject-cn", "accept", "prefix", "payments-"))));
            publishRuntime(plane, listener, REGION, null, List.of(forwardRule()));
            ArgumentCaptor<Backend> backend = ArgumentCaptor.forClass(Backend.class);
            verify(networks, timeout(10_000)).publishFrontend(eq(LISTENER), eq(LB), eq(443), any(), backend.capture());
            int port = backend.getValue().port();

            assertRelaysToTheTarget(ClientCertificates.context(certificate.certificatePem(), admitted), port);
            assertRelaysNothing(ClientCertificates.context(certificate.certificatePem()), port);
            assertRelaysNothing(ClientCertificates.context(certificate.certificatePem(),
                    ClientCertificates.client("CN=orders-1", root).sign()), port);
            assertRelaysNothing(ClientCertificates.context(certificate.certificatePem(),
                    ClientCertificates.client("CN=payments-1", ClientCertificates.root("Clients")).sign()), port);

            plane.trustStores.addRevocations(REGION, trustStore,
                    List.of(ClientCertificates.revocationList(root, root, admitted.certificate())));
            assertRelaysNothing(ClientCertificates.context(certificate.certificatePem(), admitted), port);
        } finally {
            plane.shutdown();
            target.close();
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /** The listener ends the connection without a byte from the target. */
    private static void assertRelaysNothing(SSLContext context, int port) {
        try (SSLSocket client = open(context, port)) {
            client.getOutputStream().write("ping".getBytes(StandardCharsets.US_ASCII));
            assertEquals(-1, client.getInputStream().read());
        } catch (SocketTimeoutException open) {
            throw new AssertionError("The listener kept the connection open", open);
        } catch (Exception closed) {
            assertTrue(closed instanceof IOException, () -> "Unexpected " + closed);
        }
    }

    /** A loopback target that answers each read with "target got: " and the bytes it read. */
    private static NetServer echoTarget(Vertx vertx) throws Exception {
        NetServer target = vertx.createNetServer(new NetServerOptions().setHost("127.0.0.1").setPort(0))
                .connectHandler(socket -> socket.handler(buffer ->
                        socket.write(Buffer.buffer("target got: ").appendBuffer(buffer))));
        target.listen().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        return target;
    }

    /**
     * A started data plane with frontends enabled, whose network load balancer {@link #LB} and target group
     * {@link #TG} forward to {@code targetPort} on the loopback address.
     */
    private static ElbV2DataPlane plane(Vertx vertx, ElbV2VpcNetworkManager networks, int targetPort) {
        when(networks.frontendsEnabled()).thenReturn(true);
        when(networks.selectFrontend(anyString(), anyString(), anyInt())).thenReturn(true);
        when(networks.healthProbeProxy(any(), anyString())).thenReturn(ElbV2VpcNetworkManager.BackendProxy.DIRECT);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        ElbV2MergeTestFixtures.endpointConfiguration(config, config.services());
        ElbV2DataPlane plane = new ElbV2DataPlane((Route53Service) null, networks);
        plane.vertx = vertx;
        plane.config = config;
        plane.elbV2Service = mock(ElbV2Service.class);
        plane.certificateResolver = mock(CertificateReferenceResolver.class);
        plane.tlsProxyServer = mock(TlsProxyServer.class);
        plane.healthChecker = mock(ElbV2HealthChecker.class);
        when(plane.healthChecker.isHealthy(anyString(), any(), anyInt())).thenReturn(true);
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
        LoadBalancer balancer = new LoadBalancer();
        balancer.setLoadBalancerArn(LB);
        balancer.setType("network");
        balancer.setDnsName("edge.elb.example.test");
        when(plane.elbV2Service.getLoadBalancerForListener(REGION, LISTENER, LB)).thenReturn(balancer);
        when(plane.elbV2Service.getLoadBalancer(REGION, LB)).thenReturn(balancer);
        plane.init();
        return plane;
    }

    private static Rule forwardRule() {
        Action forward = new Action();
        forward.setType("forward");
        forward.setTargetGroupArn(TG);
        Rule rule = new Rule();
        rule.setPriority("default");
        rule.setActions(List.of(forward));
        return rule;
    }

    /** Makes {@code listener} a TLS listener whose default certificate resolves to {@code certificate}. */
    private static void servesTls(ElbV2DataPlane plane, Listener listener, GeneratedCertificate certificate) {
        listener.setProtocol("TLS");
        listener.setDefaultCertificate("arn:aws:acm:" + REGION + ":" + ACCOUNT + ":certificate/edge");
        when(plane.certificateResolver.publishedMaterial(LISTENER, REGION, listener.getDefaultCertificate()))
                .thenReturn(new CertificateMaterial(listener.getDefaultCertificate(),
                        certificate.certificatePem(), certificate.privateKeyPem(), null));
    }

    private static void assertRelaysToTheTarget(SSLContext trust, int port) throws Exception {
        try (SSLSocket client = open(trust, port)) {
            // The listener has no ALPN policy, so a client offering h2 and http/1.1 is given neither: it speaks 1.1.
            assertEquals("", client.getApplicationProtocol());
            client.getOutputStream().write("ping".getBytes(StandardCharsets.US_ASCII));
            byte[] answer = new byte["target got: ping".length()];
            new DataInputStream(client.getInputStream()).readFully(answer);
            assertEquals("target got: ping", new String(answer, StandardCharsets.US_ASCII));
        }
    }

    /** The name of the last frontend selection change made for {@link #LISTENER}: selectFrontend or forgetFrontend. */
    private static String lastFrontendChange(ElbV2VpcNetworkManager networks) {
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

    private static SSLSocket open(SSLContext context, int port) throws Exception {
        return open(context, port, "router.example.test", "PROXY TCP4 192.0.2.1 192.0.2.2 40000 443\r\n");
    }

    private static SSLSocket open(SSLContext context, int port, String name, String preface) throws Exception {
        Socket tcp = new Socket();
        tcp.connect(new InetSocketAddress("127.0.0.1", port), 2000);
        tcp.setSoTimeout(5000);
        tcp.getOutputStream().write(preface.getBytes(StandardCharsets.US_ASCII));
        SSLSocket tls = (SSLSocket) context.getSocketFactory().createSocket(tcp, name, port, true);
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

    private static SSLContext trust(GeneratedCertificate certificate) throws Exception {
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        store.setCertificateEntry("cert", Pem.parseCertificate(certificate.certificatePem()));
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        return context;
    }
}
