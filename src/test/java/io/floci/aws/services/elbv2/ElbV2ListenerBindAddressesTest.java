package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsProxyServer;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.floci.aws.testutil.RefusingListenerAddresses;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.internal.net.NetServerInternal;
import io.vertx.core.net.NetServerOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.publishRuntime;
import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.removeRuntime;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * The addresses a listener port load balancers share listens on, on real addresses of this host: 127.0.0.2 stands for
 * the Docker bridge address, or for an address of the host the port must not answer on.
 */
@ResourceLock(ParallelLocks.PORTS)
class ElbV2ListenerBindAddressesTest {

    private static final String REGION = "us-west-2";

    private final Vertx vertx = Vertx.vertx();
    private final ElbV2DataPlane plane = new ElbV2DataPlane();
    private int port;

    @AfterEach
    void close() throws Exception {
        plane.shutdown();
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private void wire() throws IOException {
        port = FreePorts.anyInterfacePort();
        EmulatorConfig config = configuration();
        plane.vertx = vertx;
        plane.config = config;
        plane.elbV2Service = mock(ElbV2Service.class);
        plane.certificateResolver = mock(CertificateReferenceResolver.class);
        plane.tlsProxyServer = mock(TlsProxyServer.class);
    }

    /** Built outside CDI, as before the bind followed the API it listened on every address. */
    @Test
    @Timeout(30)
    void aListenerPortOfADataPlaneBuiltOutsideCdiListensOnLoopbackOnly() throws Exception {
        wire();
        Listener http = listener("HTTP");
        when(plane.elbV2Service.getLoadBalancerForListener(REGION, http.getListenerArn(), http.getLoadBalancerArn()))
                .thenReturn(loadBalancer());

        publishRuntime(plane, http, REGION, port, List.of(fixedResponse()));

        awaitAccepting("127.0.0.1");
        assertTrue(get("127.0.0.1").contains("load-balancer"));
        assertFalse(accepts("127.0.0.2"), "another address of this host must not reach the load balancer");
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "TCP"})
    @Timeout(30)
    void aListenerPortListensOnEveryAddressItIsGivenAndClosesThemAllTogether(String protocol) throws Exception {
        wire();
        plane.listenerAddresses = HostListenerAddresses.fixed("127.0.0.1", "127.0.0.2");
        Listener listener = listener(protocol);
        when(plane.elbV2Service.getLoadBalancerForListener(
                REGION, listener.getListenerArn(), listener.getLoadBalancerArn())).thenReturn(loadBalancer());

        publishRuntime(plane, listener, REGION, port, List.of(protocol.equals("TCP") ? forward() : fixedResponse()));

        awaitAccepting("127.0.0.1");
        awaitAccepting("127.0.0.2");
        if (protocol.equals("HTTP")) {
            assertTrue(get("127.0.0.2").contains("load-balancer"), "the bridge address serves the same listener");
        }
        assertFalse(accepts("127.0.0.3"));

        removeRuntime(plane, listener.getListenerArn(), port);

        awaitRefused("127.0.0.1");
        awaitRefused("127.0.0.2");
    }

    /**
     * A server that cannot be created for a later address leaves the earlier ones never listening: one that listened
     * would open after the failure and close again a moment later.
     */
    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "TCP"})
    @Timeout(30)
    void aPortThatFailsToOpenOnALaterAddressListensOnNoAddress(String protocol) throws Exception {
        wire();
        List<Object> created = new CopyOnWriteArrayList<>();
        Vertx failing = spy(vertx);
        doAnswer(invocation -> {
            HttpServerOptions options = invocation.getArgument(0);
            failOnTheLastAddress(options.getHost());
            return watched(HttpServer.class, invocation.callRealMethod(), created);
        }).when(failing).createHttpServer(any(HttpServerOptions.class));
        doAnswer(invocation -> {
            NetServerOptions options = invocation.getArgument(0);
            failOnTheLastAddress(options.getHost());
            return watched(NetServerInternal.class, invocation.callRealMethod(), created);
        }).when(failing).createNetServer(any(NetServerOptions.class));
        plane.vertx = failing;
        plane.listenerAddresses = HostListenerAddresses.fixed("127.0.0.1", "127.0.0.2", "127.0.0.3");
        Listener listener = listener(protocol);
        when(plane.elbV2Service.getLoadBalancerForListener(
                REGION, listener.getListenerArn(), listener.getLoadBalancerArn())).thenReturn(loadBalancer());

        assertThrows(RuntimeException.class, () -> publishRuntime(
                plane, listener, REGION, port, List.of(protocol.equals("TCP") ? forward() : fixedResponse())));

        assertEquals(2, created.size(), "the servers of the first two addresses were created");
        for (Object server : created) {
            assertTrue(mockingDetails(server).getInvocations().stream()
                            .noneMatch(call -> call.getMethod().getName().equals("listen")),
                    "no server of the port was asked to listen once one could not be created");
        }
        assertFalse(accepts("127.0.0.1"));
        assertFalse(accepts("127.0.0.2"));
    }

    private static void failOnTheLastAddress(String host) {
        if ("127.0.0.3".equals(host)) {
            throw new IllegalStateException("cannot open on 127.0.0.3");
        }
    }

    /** {@code server} behind a mock that passes every call on to it and remembers them. */
    private static <T> T watched(Class<T> type, Object server, List<Object> created) {
        T watched = mock(type, delegatesTo(server));
        created.add(watched);
        return watched;
    }

    /** A request its admission refuses, as one on the bridge address from no Docker network, is closed. */
    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "TCP"})
    @Timeout(30)
    void aListenerPortClosesAConnectionItsAdmissionRefuses(String protocol) throws Exception {
        wire();
        plane.listenerAddresses = new RefusingListenerAddresses();
        Listener listener = listener(protocol);
        when(plane.elbV2Service.getLoadBalancerForListener(
                REGION, listener.getListenerArn(), listener.getLoadBalancerArn())).thenReturn(loadBalancer());

        publishRuntime(plane, listener, REGION, port, List.of(protocol.equals("TCP") ? forward() : fixedResponse()));

        awaitAccepting("127.0.0.1");
        awaitAccepting("127.0.0.2");
        if (protocol.equals("HTTP")) {
            assertTrue(get("127.0.0.1").contains("load-balancer"));
        }
        assertFalse(answered("127.0.0.2"), "the refused connection is closed unanswered");
    }

    /** Whether a request on {@code address} gets any answer before the connection closes. */
    private boolean answered(String address) {
        try {
            return !get(address).isEmpty();
        } catch (IOException closed) {
            return false;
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

    private void awaitAccepting(String address) throws InterruptedException {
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

    private String get(String address) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), 1500);
            socket.setSoTimeout(3000);
            socket.getOutputStream().write(("GET / HTTP/1.1\r\nHost: lb.example.test:" + port
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private Listener listener(String protocol) {
        Listener listener = new Listener();
        listener.setListenerArn("arn:aws:elasticloadbalancing:us-west-2:000000000000:listener/app/lb/1/2");
        listener.setLoadBalancerArn("arn:aws:elasticloadbalancing:us-west-2:000000000000:loadbalancer/app/lb/1");
        listener.setPort(port);
        listener.setProtocol(protocol);
        return listener;
    }

    private static LoadBalancer loadBalancer() {
        LoadBalancer loadBalancer = new LoadBalancer();
        loadBalancer.setDnsName("lb.example.test");
        return loadBalancer;
    }

    private static Rule fixedResponse() {
        Action response = new Action();
        response.setType("fixed-response");
        response.setFixedResponseStatusCode("200");
        response.setFixedResponseContentType("text/plain");
        response.setFixedResponseMessageBody("load-balancer");
        return rule(response);
    }

    private static Rule forward() {
        Action forward = new Action();
        forward.setType("forward");
        forward.setTargetGroupArn("arn:aws:elasticloadbalancing:us-west-2:000000000000:targetgroup/tg/5");
        return rule(forward);
    }

    private static Rule rule(Action action) {
        Rule rule = new Rule();
        rule.setPriority("default");
        rule.setActions(List.of(action));
        return rule;
    }

    private static EmulatorConfig configuration() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.TlsConfig tls = mock(EmulatorConfig.TlsConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.ElbV2ServiceConfig elbv2 = mock(EmulatorConfig.ElbV2ServiceConfig.class);
        EmulatorConfig.DnsConfig dns = mock(EmulatorConfig.DnsConfig.class);
        when(config.port()).thenReturn(0);
        when(config.baseUrl()).thenReturn("http://localhost:4566");
        when(config.dns()).thenReturn(dns);
        when(config.tls()).thenReturn(tls);
        when(tls.enabled()).thenReturn(false);
        when(config.services()).thenReturn(services);
        ElbV2MergeTestFixtures.endpointConfiguration(config, services);
        when(services.elbv2()).thenReturn(elbv2);
        when(elbv2.enabled()).thenReturn(true);
        when(elbv2.mock()).thenReturn(false);
        when(config.security()).thenReturn(mock(EmulatorConfig.SecurityConfig.class));
        return config;
    }
}
