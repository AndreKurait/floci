package io.floci.aws.services.elbv2;

import io.floci.aws.config.LoadBalancerProxySources;
import io.floci.aws.config.LoadBalancerProxySources.Backend;
import io.floci.aws.config.LoadBalancerProxySources.Destination;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.tls.TlsCertificateGenerator.GeneratedCertificate;
import io.floci.aws.services.ec2.net.VpcRoutingManager;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.publishRuntime;
import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.removeRuntime;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.REGION;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.answers;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.balancer;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.certificate;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.certify;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.connect;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.get;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.listener;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.open;
import static io.floci.aws.services.elbv2.ElbV2SharedHttpsPort.trust;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class ElbV2OwnedFrontendTlsTest {
    /** A client may name another load balancer here. */
    private static final String FORWARDED = "Forwarded: for=198.51.100.8;host=second.example.test\r\n";

    @Test
    @Timeout(30)
    void acceptedControlPortStillServesHttpAndTheWholeAlbSelectsItsSharedRoute() throws Exception {
        assertSharedRoute(false);
    }

    @Test
    @Timeout(30)
    void readyControlPortDoesNotReplaceSharedSniRouteReadiness() throws Exception {
        assertSharedRoute(true);
    }

    private void assertSharedRoute(boolean delaySniRoute) throws Exception {
        AtomicReference<Runnable> deferredRoute = new AtomicReference<>();
        AtomicInteger missingRouteFailures = new AtomicInteger();
        LoadBalancerProxySources sources = new LoadBalancerProxySources();
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        when(networks.frontendsEnabled()).thenReturn(true);
        GeneratedCertificate certificate = certificate("first.example.test");
        try (ElbV2SharedHttpsPort shared = new ElbV2SharedHttpsPort(
                new ElbV2DataPlane((Route53Service) null, networks), sources, certificate("api.example.test"))) {
            ElbV2DataPlane plane = shared.plane;
            int sharedPort = shared.port;
            Vertx vertx = shared.vertx;
            Vertx localBindings = mock(Vertx.class, delegatesTo(vertx));
            // The real shared server is exercised on its native port, confined to test loopback.
            doAnswer(call -> {
                HttpServerOptions options = call.getArgument(0);
                HttpServer server = vertx.createHttpServer(options.setHost("127.0.0.1"));
                if (delaySniRoute && options.isSsl() && !options.isUseProxyProtocol()) {
                    HttpServer delayed = mock(HttpServer.class, delegatesTo(server));
                    doAnswer(listen -> {
                        Promise<HttpServer> publication = Promise.promise();
                        Future<HttpServer> binding = server.listen();
                        binding.onSuccess(started -> deferredRoute.set(() -> publication.complete(started)))
                                .onFailure(publication::fail);
                        return publication.future();
                    }).when(delayed).listen();
                    return delayed;
                }
                return server;
            }).when(localBindings).createHttpServer(any(HttpServerOptions.class));
            plane.vertx = localBindings;
            ElbV2FrontendManager manager = new ElbV2FrontendManager(shared.config,
                    mock(ContainerLifecycleManager.class), mock(VpcRoutingManager.class), sources);
            when(networks.selectFrontend(anyString(), anyString(), anyInt())).thenAnswer(call ->
                    manager.select(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
            when(networks.forgetFrontend(anyString())).thenAnswer(call -> manager.forget(call.getArgument(0)));
            Listener https = publish(plane, sharedPort, "first", certificate);
            Listener control = plainListener(plane);
            assertTrue(manager.usesSharedListener(https.getLoadBalancerArn()));
            ElbV2TlsReadiness.await(Duration.ofSeconds(10), () -> {
                try (Socket client = connect("127.0.0.1", 1080)) {
                    String response = get(client, "first.elb.example.test", "");
                    assertTrue(response.startsWith("HTTP/1.1 200") && response.contains("control-port"));
                }
            });
            if (delaySniRoute) {
                ElbV2TlsReadiness.await(() -> assertNotNull(deferredRoute.get()));
            }
            ElbV2TlsReadiness.await(Duration.ofSeconds(10), () -> {
                try (SSLSocket socket = ElbV2TlsReadiness.connect(() -> {
                    try {
                        return open(trust(certificate), sharedPort, "127.0.0.4", "", "first.example.test", true);
                    } catch (SSLException failure) {
                        Runnable publishRoute = deferredRoute.getAndSet(null);
                        if (publishRoute != null) {
                            missingRouteFailures.incrementAndGet();
                            publishRoute.run();
                        }
                        throw failure;
                    }
                })) {
                    assertTrue(ElbV2SharedHttpsPort.request(socket, "first.example.test", FORWARDED, certificate)
                            .contains("first"));
                }
            });
            if (delaySniRoute) {
                assertEquals(1, missingRouteFailures.get(), "The first SNI request must precede route publication");
            }
            verify(networks, never()).publishFrontend(anyString(), anyString(), eq(1080), any(), any());
            removeRuntime(plane, control.getListenerArn(), 1080);
            assertFalse(manager.usesSharedListener(https.getLoadBalancerArn()));
            removeRuntime(plane, https.getListenerArn(), sharedPort);
        }
    }

    @Test
    @Timeout(40)
    void noSniUsesOnlyTheDestinationListenersCertificateAndKeepsApiTlsSeparate() throws Exception {
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        when(networks.frontendsEnabled()).thenReturn(true);
        GeneratedCertificate apiCertificate = certificate("api.example.test");
        GeneratedCertificate first = certificate("first.example.test");
        GeneratedCertificate second = certificate("second.example.test");
        SSLContext trust = trust(apiCertificate, first, second);
        LoadBalancerProxySources sources = new LoadBalancerProxySources();
        Map<String, Object> current = new ConcurrentHashMap<>();
        Object firstNode = new Object();
        Object secondNode = new Object();
        doAnswer(call -> {
            String arn = call.getArgument(0);
            Object owner = call.getArgument(3);
            Backend backend = call.getArgument(4);
            boolean isFirst = arn.contains("/first/");
            current.put(arn, owner);
            sources.register(isFirst ? firstNode : secondNode, isFirst ? "127.0.0.2" : "127.0.0.3",
                    Map.of(new Destination(isFirst ? "172.16.0.10" : "172.16.0.11", 443), backend));
            return null;
        }).when(networks).publishFrontend(anyString(), anyString(), anyInt(), any(), any());
        doAnswer(call -> {
            String arn = call.getArgument(0);
            if (current.remove(arn, call.getArgument(1))) {
                sources.revoke(arn.contains("/first/") ? firstNode : secondNode);
            }
            return null;
        }).when(networks).withdrawFrontend(anyString(), any());
        try (ElbV2SharedHttpsPort shared = new ElbV2SharedHttpsPort(
                new ElbV2DataPlane((Route53Service) null, networks), sources, apiCertificate)) {
            ElbV2DataPlane plane = shared.plane;
            int sharedPort = shared.port;
            Listener firstListener = publish(plane, sharedPort, "first", first);
            Listener secondListener = publish(plane, sharedPort, "second", second);
            ElbV2TlsReadiness.await(Duration.ofSeconds(10), () -> assertTrue(
                    request(trust, sharedPort, "127.0.0.2", "172.16.0.10", "first.example.test",
                            "first.example.test", false, first).contains("first")));
            assertTrue(request(trust, sharedPort, "127.0.0.3", "172.16.0.11", "second.example.test",
                    "second.example.test", false, second).contains("second"));
            assertTrue(request(trust, sharedPort, "127.0.0.2", "172.16.0.10", "first.example.test",
                    "second.example.test", true, first).contains("first"), "Host cannot select another ALB");
            assertThrows(SSLHandshakeException.class, () -> request(trust, sharedPort, "127.0.0.2",
                    "172.16.0.10", "second.example.test", "second.example.test", false, second));
            assertTrue(request(trust, sharedPort, "127.0.0.4", null, "api.example.test",
                    "api.example.test", false, apiCertificate).contains("api-control"));

            GeneratedCertificate rotated = certificate("first.example.test");
            publish(plane, sharedPort, "first", rotated);
            SSLContext updated = trust(apiCertificate, rotated, second);
            assertTrue(request(updated, sharedPort, "127.0.0.2", "172.16.0.10", "first.example.test",
                    "first.example.test", false, rotated).contains("first"));
            removeRuntime(plane, firstListener.getListenerArn(), sharedPort);
            assertThrows(Exception.class, () -> request(updated, sharedPort, "127.0.0.2", "172.16.0.10",
                    "first.example.test", "first.example.test", false, rotated));
            assertTrue(request(updated, sharedPort, "127.0.0.3", "172.16.0.11", "second.example.test",
                    "second.example.test", false, second).contains("second"));
            removeRuntime(plane, secondListener.getListenerArn(), sharedPort);
        }
    }

    private static Listener publish(ElbV2DataPlane plane, int port, String name, GeneratedCertificate certificate) {
        Listener listener = listener("HTTPS", name, port);
        balancer(plane, listener, name + ".elb.example.test");
        certify(plane, listener, certificate);
        publishRuntime(plane, listener, REGION, port, List.of(answers(name)));
        return listener;
    }

    private static Listener plainListener(ElbV2DataPlane plane) {
        Listener listener = listener("HTTP", "first", 1080);
        listener.setListenerArn(listener.getLoadBalancerArn().replace(":loadbalancer/", ":listener/") + "/control");
        balancer(plane, listener, "first.elb.example.test");
        publishRuntime(plane, listener, REGION, 1080, List.of(answers("control-port")));
        return listener;
    }

    private static String request(SSLContext context, int port, String peer, String destination, String name,
                                  String host, boolean sni, GeneratedCertificate expected) throws Exception {
        String preface = destination == null ? "" : "PROXY TCP4 172.16.0.14 " + destination + " 40000 443\r\n";
        try (SSLSocket socket = open(context, port, peer, preface, name, sni)) {
            return ElbV2SharedHttpsPort.request(socket, host, FORWARDED, expected);
        }
    }
}
