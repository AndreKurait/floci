package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.LoadBalancerProxySources.Backend;
import io.floci.aws.config.TlsProxyServer;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.CertificateReferenceResolver.CertificateMaterial;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.tls.TlsCertificateGenerator.GeneratedCertificate;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.elbv2.ElbV2VpcNetworkManager.BackendProxy;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.testing.ClientAnswers;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TlsTrust;
import io.floci.aws.testutil.FreePorts;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.Http2Settings;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.http.StreamResetException;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.SocketAddress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static io.floci.aws.services.elbv2.ElbV2PublicationTestSupport.publishRuntime;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The HTTP/2 connections of an HTTPS listener: "Application Load Balancers provide native support for HTTP/2". */
@ResourceLock(ParallelLocks.PORTS)
class ElbV2Http2ListenerTest {

    private static final String REGION = "us-east-1";
    private static final String ELB = "arn:aws:elasticloadbalancing:us-east-1:000000000000:";
    private static final String BALANCER = ELB + "loadbalancer/app/web/1";
    private static final String HOST = "web-1.elb.localhost.floci.io";
    private static final long INTERNAL_ERROR = 0x2;
    private static final int MAX_REQUEST_HEADER_SIZE = ElbV2DataPlane.MAX_REQUEST_HEADER_SIZE;

    private final AtomicReference<Backend> frontend = new AtomicReference<>();
    private final LoadBalancer balancer = new LoadBalancer();
    private final Listener listener = new Listener();
    private final GeneratedCertificate certificate =
            new CertificateGenerator().generateSelfSignedCertificate(HOST, List.of(), KeyAlgorithm.RSA_2048);
    private Vertx vertx;
    private ElbV2DataPlane plane;
    private HttpClient client;

    @BeforeEach
    void setUp() throws Exception {
        vertx = Vertx.vertx();
        ElbV2VpcNetworkManager networks = mock(ElbV2VpcNetworkManager.class);
        when(networks.frontendsEnabled()).thenReturn(true);
        doAnswer(call -> {
            frontend.set(call.getArgument(4));
            return null;
        }).when(networks).publishFrontend(anyString(), anyString(), anyInt(), any(), any());
        when(networks.proxy(BALANCER)).thenReturn(BackendProxy.DIRECT);
        plane = new ElbV2DataPlane((Route53Service) null, networks);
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
        plane.init();

        balancer.setLoadBalancerArn(BALANCER);
        balancer.setType("application");
        balancer.setDnsName(HOST);
        when(plane.elbV2Service.getLoadBalancer(REGION, BALANCER)).thenReturn(balancer);
        listener.setListenerArn(ELB + "listener/app/web/1/2");
        listener.setLoadBalancerArn(BALANCER);
        listener.setPort(FreePorts.anyInterfacePort());
        listener.setProtocol("HTTPS");
        listener.setDefaultCertificate("arn:aws:acm:us-east-1:000000000000:certificate/web");
        when(plane.certificateResolver.publishedMaterial(anyString(), eq(REGION), anyString())).thenReturn(
                new CertificateMaterial(listener.getDefaultCertificate(), certificate.certificatePem(),
                        certificate.privateKeyPem(), null));
        client = vertx.createHttpClient(new HttpClientOptions().setProtocolVersion(HttpVersion.HTTP_2)
                .setSsl(true).setUseAlpn(true).setTrustAll(true).setVerifyHost(false)
                .setInitialSettings(new Http2Settings().setMaxHeaderListSize(MAX_REQUEST_HEADER_SIZE)),
                new PoolOptions().setHttp2MaxSize(1));
    }

    @AfterEach
    void tearDown() throws Exception {
        plane.shutdown();
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    /** "Entire request header: 64 K", whichever version of HTTP the client speaks. */
    @Test
    void anHttp2RequestMayHaveAsLargeAHeaderAsAnHttp11One() throws Exception {
        publishRuntime(plane, listener, REGION, null, List.of(rule(fixedResponse("served"))));
        plane.awaitPort(listener.getPort());

        HttpClientRequest request = request("/");
        for (int cookie = 0; cookie < 4; cookie++) {
            request.putHeader("x-session-" + cookie, "s".repeat(15_000));
        }

        assertEquals("200 served over HTTP_2", get(answer(request, response -> response.body().map(body ->
                response.statusCode() + " " + body + " over " + response.version()))));
        assertEquals(128, assertInstanceOf(Http2Settings.class, request.connection().remoteSettings())
                .getMaxConcurrentStreams());
    }

    /** One target that is replaced while it answers must not end what other targets answer the same client. */
    @Test
    void aTargetThatBreaksOffItsAnswerEndsOnlyItsOwnHttp2Request() throws Exception {
        Promise<Void> broken = Promise.promise();
        Promise<Void> asked = Promise.promise();
        NetServer target = vertx.createNetServer(new NetServerOptions().setHost("127.0.0.1").setPort(0))
                .connectHandler(socket -> socket.handler(request -> {
                    if (request.toString(StandardCharsets.US_ASCII).startsWith("GET /whole")) {
                        asked.complete();
                        broken.future().onSuccess(ignored ->
                                socket.write("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nwhole"));
                    } else {
                        socket.write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\npart").onSuccess(ignored ->
                                socket.close());
                    }
                }));
        publishRuntime(plane, listener, REGION, null, List.of(rule(forward(get(target.listen()).actualPort()))));
        plane.awaitPort(listener.getPort());

        HttpClientRequest whole = request("/whole");
        Future<String> answer = answer(whole, HttpClientResponse::body).map(Object::toString);
        get(asked.future());
        HttpClientRequest cut = request("/cut");
        assertSame(whole.connection(), cut.connection());

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> get(answer(cut, HttpClientResponse::body)));
        assertEquals(INTERNAL_ERROR, assertInstanceOf(StreamResetException.class, failure.getCause()).getCode());
        broken.complete();
        assertEquals("whole", get(answer));
    }

    /** A target group of protocol version HTTP2 gets its requests in HTTP/2 over cleartext, by prior knowledge. */
    @Test
    void aTargetGroupOfProtocolVersionHttp2IsAskedInHttp2() throws Exception {
        HttpServer target = vertx.createHttpServer().requestHandler(request ->
                request.response().end("version=" + request.version())).listen(0, "127.0.0.1").toCompletionStage()
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        publishRuntime(plane, listener, REGION, null, List.of(rule(forward(target.actualPort(), "HTTP2"))));
        plane.awaitPort(listener.getPort());

        assertEquals("version=HTTP_2", get(answer(request("/"), HttpClientResponse::body)).toString());
        get(target.close());
    }

    /** The target gets the Host of the request as its authority: a Host field beside one that differs is malformed. */
    @Test
    void aHostReachesAnHttp2TargetAsItsAuthority() throws Exception {
        HttpServer target = vertx.createHttpServer().requestHandler(request ->
                request.response().end("authority=" + request.authority())).listen(0, "127.0.0.1").toCompletionStage()
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        publishRuntime(plane, listener, REGION, null, List.of(rule(forward(target.actualPort(), "HTTP2"))));
        plane.awaitPort(listener.getPort());

        String answer = get(answer(request("/"), HttpClientResponse::body)).toString();
        assertTrue(answer.startsWith("authority=" + HOST), answer);
        get(target.close());
    }

    /** One HTTP/2 target that breaks off its answer resets that request's stream, and no other on the connection. */
    @Test
    void aBrokenAnswerOfAnHttp2TargetEndsOnlyItsOwnRequest() throws Exception {
        HttpServer target = vertx.createHttpServer().requestHandler(request -> {
            if (request.path().equals("/cut")) {
                request.response().setChunked(true).write("part").onSuccess(ignored ->
                        request.response().reset(INTERNAL_ERROR));
            } else {
                request.response().end("whole");
            }
        }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        publishRuntime(plane, listener, REGION, null, List.of(rule(forward(target.actualPort(), "HTTP2"))));
        plane.awaitPort(listener.getPort());

        HttpClientRequest cut = request("/cut");
        HttpClientRequest whole = request("/whole");
        assertSame(cut.connection(), whole.connection());
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> get(answer(cut, HttpClientResponse::body)));
        assertEquals(INTERNAL_ERROR, assertInstanceOf(StreamResetException.class, failure.getCause()).getCode());
        assertEquals("whole", get(answer(whole, HttpClientResponse::body)).toString());
        get(target.close());
    }

    /** The 64 KB of headers of an HTTP/2 request reach an HTTP/2 target, and its answer's 40 KB header comes back. */
    @Test
    void aLargeHeaderPassesBothWaysThroughAnHttp2Target() throws Exception {
        HttpServer target = vertx.createHttpServer(new HttpServerOptions().setMaxHeaderSize(MAX_REQUEST_HEADER_SIZE)
                .setInitialSettings(new Http2Settings().setMaxHeaderListSize(MAX_REQUEST_HEADER_SIZE)))
                .requestHandler(request -> request.response()
                        .putHeader("x-echo", request.getHeader("x-big"))
                        .end(String.valueOf(request.getHeader("x-big").length())))
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        publishRuntime(plane, listener, REGION, null, List.of(rule(forward(target.actualPort(), "HTTP2"))));
        plane.awaitPort(listener.getPort());

        String big = "b".repeat(40_000);
        AtomicReference<String> echoed = new AtomicReference<>();
        String body = get(answer(request("/").putHeader("x-big", big), response -> {
            echoed.set(response.getHeader("x-echo"));
            return response.body();
        })).toString();
        assertEquals("40000", body);
        assertEquals(big, echoed.get());
        get(target.close());
    }

    /** A target that answers in HTTP/2 takes the 128 requests in parallel that an ALB takes on one connection. */
    @Test
    void aTargetTakesTheRequestsInParallelOfOneConnection() throws Exception {
        HttpServer target = vertx.createHttpServer().requestHandler(request ->
                request.response().end("ok")).listen(0, "127.0.0.1").toCompletionStage()
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        publishRuntime(plane, listener, REGION, null, List.of(rule(forward(target.actualPort(), "HTTP2"))));
        plane.awaitPort(listener.getPort());

        List<Future<String>> answers = new ArrayList<>();
        for (int i = 0; i < 128; i++) {
            answers.add(answer(request("/" + i), HttpClientResponse::body).map(Object::toString));
        }
        for (Future<String> answer : answers) {
            assertEquals("ok", get(answer));
        }
        get(target.close());
    }

    /** The clients in the VPC reach the listener on a server of its own, those of Floci's address on a shared one. */
    @Test
    void aChangedRoutingHttp2AttributeReachesBothServersOfTheListener() throws Exception {
        publishRuntime(plane, listener, REGION, null, List.of(rule(fixedResponse("served"))));
        plane.awaitPort(listener.getPort());
        await().atMost(Duration.ofSeconds(10)).until(() -> frontend.get() != null);

        for (String enabled : List.of("true", "false", "true")) {
            Backend before = frontend.get();
            balancer.getAttributes().put("routing.http2.enabled", enabled);
            plane.restartSecureListeners(BALANCER);
            await().atMost(Duration.ofSeconds(10)).until(() -> frontend.get() != before);

            String expected = "true".equals(enabled) ? "h2" : "";
            assertEquals(expected, negotiated(listener.getPort(), ""));
            assertEquals(expected, negotiated(frontend.get().port(),
                    "PROXY TCP4 172.16.0.14 172.16.0.10 40000 443\r\n"));
        }
    }

    /**
     * Whoever publishes or removes a listener holds its port meanwhile. A server that closes beside a listener that
     * starts one would leave the port with neither.
     */
    @Test
    void aRestartWaitsForWhoHoldsThePort() throws Exception {
        publishRuntime(plane, listener, REGION, null, List.of(rule(fixedResponse("served"))));
        plane.awaitPort(listener.getPort());
        Thread restarting = Thread.ofPlatform().unstarted(() -> plane.restartSecureListeners(BALANCER));

        assertTrue(plane.updateListener(listener.getPort(), () -> {
            restarting.start();
            return Thread.State.BLOCKED == await().atMost(Duration.ofSeconds(10)).pollDelay(Duration.ZERO)
                    .pollInterval(Duration.ofMillis(10)).until(restarting::getState,
                            Set.of(Thread.State.BLOCKED, Thread.State.TERMINATED)::contains);
        }));
        assertTrue(restarting.join(Duration.ofSeconds(10)));
        assertEquals(HttpVersion.HTTP_2, get(request("/").send()).version());
    }

    /** A gRPC call, which the load balancer passes on as the HTTP/2 request it is: "te: trailers" and a POST. */
    @Test
    void aGrpcTargetsStatusComesBackInItsTrailers() throws Exception {
        HttpServer target = vertx.createHttpServer().requestHandler(request -> {
            if (request.path().equals("/only")) {
                request.response().putHeader("grpc-status", "12").end();
            } else {
                request.response().putHeader("content-type", "application/grpc").setChunked(true).write("frame");
                request.response().putTrailer("grpc-status", "0");
                request.response().end();
            }
        }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        publishRuntime(plane, listener, REGION, null, List.of(rule(forward(target.actualPort(), "GRPC"))));
        plane.awaitPort(listener.getPort());

        assertEquals("200 header=null trailer=0 body=frame", get(grpcCall("/pkg.Service/Call")));
        assertEquals("200 header=12 trailer=null body=", get(grpcCall("/only")));
        get(target.close());
    }

    /** An HTTP/2 target's stream reset is answered with a 502, or reaches the client with its code when the group asks. */
    @Test
    void aTargetsStreamResetIsAnsweredWith502OrForwardedWhenTheGroupAsksForIt() throws Exception {
        HttpServer target = vertx.createHttpServer().requestHandler(request -> {
            if (request.path().equals("/reset")) {
                request.response().reset(0x8L);
            } else {
                request.response().end("ok");
            }
        }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        publishRuntime(plane, listener, REGION, null, List.of(rule(forward(target.actualPort(), "HTTP2"))));
        plane.awaitPort(listener.getPort());

        assertEquals("status 502", outcome("/reset"));
        plane.elbV2Service.getTargetGroup(REGION, ELB + "targetgroup/web/1").getAttributes()
                .put("routing.http2.rst_stream_error_forwarding.enabled", "true");
        assertEquals("reset 8", outcome("/reset"));
        assertEquals("status 200", outcome("/whole"));
        get(target.close());
    }

    /** The status of the answer to a GET, or the code of the stream reset that ends it instead. */
    private String outcome(String path) throws Exception {
        try {
            return "status " + get(request(path).send()).statusCode();
        } catch (ExecutionException failure) {
            return "reset " + assertInstanceOf(StreamResetException.class, failure.getCause()).getCode();
        }
    }

    private Future<String> grpcCall(String path) {
        return client.request(new RequestOptions().setMethod(HttpMethod.POST).setHost(HOST)
                        .setPort(listener.getPort()).setURI(path)
                        .setServer(SocketAddress.inetSocketAddress(listener.getPort(), "127.0.0.1")))
                .compose(request -> {
                    request.putHeader("content-type", "application/grpc");
                    request.putHeader("te", "trailers");
                    return ClientAnswers.answer(request, "frame", response -> response.body().map(body ->
                            response.statusCode() + " header=" + response.getHeader("grpc-status")
                                    + " trailer=" + response.trailers().get("grpc-status") + " body=" + body));
                });
    }

    /**
     * Sends {@code request} and reads its answer. The reader is there before the request leaves: a body that arrives
     * before its reader is lost, and reads as empty.
     */
    private static <T> Future<T> answer(HttpClientRequest request, Function<HttpClientResponse, Future<T>> read) {
        Future<T> answer = request.response().compose(read);
        request.end();
        return answer;
    }

    private HttpClientRequest request(String path) throws Exception {
        return get(client.request(new RequestOptions().setHost(HOST).setPort(listener.getPort()).setURI(path)
                .setServer(SocketAddress.inetSocketAddress(listener.getPort(), "127.0.0.1"))));
    }

    /** What the server on {@code port} picks of a client's offer of HTTP/2 and HTTP/1.1; empty where it picks none. */
    private String negotiated(int port, String preface) throws Exception {
        Socket tcp = new Socket("127.0.0.1", port);
        tcp.setSoTimeout(5000);
        tcp.getOutputStream().write(preface.getBytes(StandardCharsets.US_ASCII));
        try (SSLSocket socket = (SSLSocket) TlsTrust.trusting(Pem.parseCertificate(certificate.certificatePem()))
                .getSocketFactory().createSocket(tcp, HOST, port, true)) {
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setServerNames(List.of(new SNIHostName(HOST)));
            parameters.setApplicationProtocols(new String[] {"h2", "http/1.1"});
            socket.setSSLParameters(parameters);
            socket.startHandshake();
            return socket.getApplicationProtocol();
        }
    }

    private static <T> T get(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private Rule rule(Action action) {
        Rule rule = new Rule();
        rule.setRuleArn(listener.getListenerArn().replace(":listener/", ":listener-rule/") + "/default");
        rule.setListenerArn(listener.getListenerArn());
        rule.setPriority("default");
        rule.setDefault(true);
        rule.setActions(List.of(action));
        rule.setConditions(List.of());
        return rule;
    }

    private static Action fixedResponse(String body) {
        Action action = new Action();
        action.setType("fixed-response");
        action.setFixedResponseStatusCode("200");
        action.setFixedResponseMessageBody(body);
        return action;
    }

    private Action forward(int targetPort) {
        return forward(targetPort, null);
    }

    private Action forward(int targetPort, String protocolVersion) {
        TargetDescription target = new TargetDescription();
        target.setId("127.0.0.1");
        target.setPort(targetPort);
        TargetGroup group = new TargetGroup();
        group.setTargetGroupArn(ELB + "targetgroup/web/1");
        group.setTargetType("ip");
        group.setProtocol("HTTP");
        group.setProtocolVersion(protocolVersion);
        group.setPort(targetPort);
        group.setTargets(List.of(target));
        when(plane.elbV2Service.getTargetGroup(REGION, group.getTargetGroupArn())).thenReturn(group);
        Action action = new Action();
        action.setType("forward");
        action.setTargetGroupArn(group.getTargetGroupArn());
        return action;
    }
}
