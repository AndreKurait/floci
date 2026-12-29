package io.floci.aws.services.elbv2;

import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketClientOptions;
import io.vertx.core.http.WebSocketConnectOptions;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.AlbFixtures.createListener;
import static io.floci.aws.testing.AlbFixtures.createLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.createTargetGroup;
import static io.floci.aws.testing.AlbFixtures.deleteListener;
import static io.floci.aws.testing.AlbFixtures.deleteLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.deleteTargetGroup;
import static io.floci.aws.testing.AlbFixtures.registerTarget;
import static io.floci.aws.testing.AlbFixtures.withHealthCheck;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a target receives through a real listener socket, against the header tables in the ALB guide. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class ElbV2ForwardedHeadersIntegrationTest {

    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261102/us-east-1/elasticloadbalancing/aws4_request";
    private static final String REGION = "us-east-1";
    private static final String CLIENT = "127.0.0.1";
    private static final String SPOOFED = "198.51.100.7";
    private static final String HOST = "forwarded.elb.invalid";
    private static final int SLOW_CHUNKS = 8;
    private static final byte[] SLOW_CHUNK = randomBytes(16 * 1024, 33);

    @Inject
    Vertx vertx;

    @Inject
    AcmService acmService;

    private final CompletableFuture<MultiMap> handshake = new CompletableFuture<>();
    private HttpServer backend;
    private int listenerPort;
    private String loadBalancerArn;
    private String targetGroupArn;
    private String listenerArn;

    @BeforeEach
    void startBackend() throws Exception {
        backend = vertx.createHttpServer()
                .requestHandler(withHealthCheck(request -> {
                    if ("/echo".equals(request.path())) {
                        request.body().onSuccess(body -> request.response()
                                .putHeader("Content-Type", String.valueOf(request.getHeader("Content-Type")))
                                .putHeader("X-Seen-Proto", String.valueOf(request.getHeader("X-Forwarded-Proto")))
                                .putHeader("X-Seen-Port", String.valueOf(request.getHeader("X-Forwarded-Port")))
                                .putHeader("X-Seen-For", String.join("|", request.headers().getAll("X-Forwarded-For")))
                                .putHeader("X-Seen-Host", String.valueOf(request.getHeader("Host")))
                                .putHeader("X-Seen-Tls-Version", String.valueOf(request.getHeader("x-amzn-tls-version")))
                                .putHeader("X-Seen-Tls-Cipher", String.valueOf(request.getHeader("x-amzn-tls-cipher-suite")))
                                .end(body));
                        return;
                    }
                    if ("/body".equals(request.path())) {
                        int size = Integer.parseInt(request.getParam("size"));
                        boolean slow = request.getParam("slow") != null;
                        request.body().onSuccess(body -> {
                            HttpServerResponse response = request.response()
                                    .putHeader("X-Received-Length", String.valueOf(body.length()))
                                    .putHeader("X-Received-Sha256", sha256(body.getBytes()))
                                    .putHeader("X-Sent-Sha256", sha256(bodyBytes(size)));
                            if (slow) {
                                response.setChunked(true);
                                streamInPieces(response, bodyBytes(size), 0);
                            } else {
                                response.end(Buffer.buffer(bodyBytes(size)));
                            }
                        });
                        return;
                    }
                    if ("/slow".equals(request.path())) {
                        streamSlowly(request.response().setChunked(true), 0);
                        return;
                    }
                    if ("websocket".equalsIgnoreCase(request.getHeader("Upgrade"))) {
                        handshake.complete(MultiMap.caseInsensitiveMultiMap().addAll(request.headers()));
                        request.toWebSocket();
                        return;
                    }
                    request.response()
                            .putHeader("X-Seen-For", String.join("|", request.headers().getAll("X-Forwarded-For")))
                            .putHeader("X-Seen-Multi", String.join("|", request.headers().getAll("X-Multi")))
                            .putHeader("X-Seen-Proto", String.valueOf(request.getHeader("X-Forwarded-Proto")))
                            .putHeader("X-Seen-Port", String.valueOf(request.getHeader("X-Forwarded-Port")))
                            .putHeader("X-Seen-Under", String.valueOf(request.getHeader("X_Under")))
                            .end("ok");
                }))
                .listen(0, "127.0.0.1")
                .toCompletionStage()
                .toCompletableFuture()
                .get(2, TimeUnit.SECONDS);
        listenerPort = FreePorts.anyInterfacePort();
        loadBalancerArn = createLoadBalancer("forwarded-headers-lb");
        targetGroupArn = createTargetGroup("forwarded-headers-tg", "ip", backend.actualPort());
        registerTarget(targetGroupArn, "127.0.0.1", backend.actualPort());
    }

    @AfterEach
    void stopBackend() throws Exception {
        deleteListener(listenerArn);
        deleteTargetGroup(targetGroupArn);
        deleteLoadBalancer(loadBalancerArn);
        backend.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
    }

    private void startHttpListener() {
        listenerArn = createListener(loadBalancerArn, targetGroupArn, listenerPort);
        await().atMost(Duration.ofSeconds(3))
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .untilAsserted(() -> assertEquals(200, send().statusCode()));
    }

    private Response send(String... forwardedFor) {
        RequestSpecification request = given()
                .baseUri("http://127.0.0.1")
                .port(listenerPort);
        for (String value : forwardedFor) {
            request.header("X-Forwarded-For", value);
        }
        return request.get("/headers");
    }

    private void setAttribute(String key, String value) {
        given()
                .formParam("Action", "ModifyLoadBalancerAttributes")
                .formParam("LoadBalancerArn", loadBalancerArn)
                .formParam("Attributes.member.1.Key", key)
                .formParam("Attributes.member.1.Value", value)
                .header("Authorization", AUTH)
            .when()
                .post("/")
            .then()
                .statusCode(200);
    }

    @Test
    void appendIsTheDefaultAndAddsTheClientAddress() {
        startHttpListener();

        assertEquals(CLIENT, send().getHeader("X-Seen-For"));
        assertEquals(SPOOFED + ", " + CLIENT, send(SPOOFED).getHeader("X-Seen-For"));
    }

    @Test
    void appendAddsTheClientPortWhenTheAttributeIsEnabled() {
        startHttpListener();
        setAttribute("routing.http.xff_client_port.enabled", "true");

        String seen = send().getHeader("X-Seen-For");

        assertTrue(seen.matches("127\\.0\\.0\\.1:\\d+"), seen);
    }

    @Test
    void theTlsVersionAndCipherHeadersReplaceTheClientsOnlyWhileTheAttributeIsOn() throws Exception {
        Certificate certificate = createHttpsListener();
        HttpClient client = http2Client(List.of(HttpVersion.HTTP_1_1));
        try {
            ElbV2TlsReadiness.await(Duration.ofSeconds(10), () -> {
                HttpClientResponse response = forgedTlsHeaders(client);
                assertEquals("forged", response.getHeader("X-Seen-Tls-Version"));
            });
            setAttribute("routing.http.x_amzn_tls_version_and_cipher_suite.enabled", "true");
            HttpClientResponse on = forgedTlsHeaders(client);
            assertTrue(on.getHeader("X-Seen-Tls-Version").startsWith("TLSv1."), on.getHeader("X-Seen-Tls-Version"));
            assertFalse("forged".equals(on.getHeader("X-Seen-Tls-Cipher")), on.getHeader("X-Seen-Tls-Cipher"));
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            releaseHttpsListener(certificate);
        }
    }

    /** A client that can only negotiate a CBC suite, which has an OpenSSL name too, gets it in the cipher header. */
    @Test
    void aCbcCipherSuiteIsNamedAsOpenSslNamesIt() throws Exception {
        Certificate certificate = createHttpsListener();
        HttpClient client = vertx.createHttpClient(new HttpClientOptions().setSsl(true).setTrustAll(true)
                .setVerifyHost(false).setForceSni(true)
                .setEnabledSecureTransportProtocols(Set.of("TLSv1.2"))
                .addEnabledCipherSuite("TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA256"));
        try {
            setAttribute("routing.http.x_amzn_tls_version_and_cipher_suite.enabled", "true");
            ElbV2TlsReadiness.await(Duration.ofSeconds(10), () -> {
                HttpClientResponse response = forgedTlsHeaders(client);
                assertEquals("TLSv1.2", response.getHeader("X-Seen-Tls-Version"));
                assertEquals("ECDHE-RSA-AES128-SHA256", response.getHeader("X-Seen-Tls-Cipher"));
            });
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            releaseHttpsListener(certificate);
        }
    }

    private HttpClientResponse forgedTlsHeaders(HttpClient client) throws Exception {
        RequestOptions options = new RequestOptions().setMethod(HttpMethod.POST)
                .setServer(SocketAddress.inetSocketAddress(listenerPort, CLIENT))
                .setHost(HOST).setPort(listenerPort).setURI("/echo");
        CompletableFuture<HttpClientResponse> answer = new CompletableFuture<>();
        vertx.getOrCreateContext().runOnContext(ignored -> client.request(options)
                .compose(request -> {
                    request.putHeader("x-amzn-tls-version", "forged");
                    request.putHeader("x-amzn-tls-cipher-suite", "forged");
                    return request.send(Buffer.buffer("x"));
                })
                .onComplete(outcome -> {
                    if (outcome.succeeded()) {
                        answer.complete(outcome.result());
                    } else {
                        answer.completeExceptionally(outcome.cause());
                    }
                }));
        return answer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void anInvalidHeaderNameIsRoutedUnlessTheListenerDropsIt() {
        startHttpListener();
        assertEquals("seen", sendWithHeader("X_Under", "seen").getHeader("X-Seen-Under"));

        setAttribute("routing.http.drop_invalid_header_fields.enabled", "true");

        assertEquals("null", sendWithHeader("X_Under", "seen").getHeader("X-Seen-Under"));
        assertEquals(200, send().statusCode());
    }

    private Response sendWithHeader(String name, String value) {
        return given().baseUri("http://127.0.0.1").port(listenerPort).header(name, value).get("/headers");
    }

    @Test
    void preserveForwardsTheClientHeaderUnchanged() {
        startHttpListener();
        setAttribute("routing.http.xff_header_processing.mode", "preserve");

        assertEquals("", send().getHeader("X-Seen-For"));
        assertEquals(SPOOFED, send(SPOOFED).getHeader("X-Seen-For"));
    }

    @Test
    void removeDropsTheClientHeader() {
        startHttpListener();
        setAttribute("routing.http.xff_header_processing.mode", "remove");

        assertEquals("", send(SPOOFED).getHeader("X-Seen-For"));
    }

    @Test
    void repeatedHeaderLinesAreJoinedInAppendAndKeptInPreserve() {
        startHttpListener();

        assertEquals("10.0.0.1, 10.0.0.2, " + CLIENT, send("10.0.0.1", "10.0.0.2").getHeader("X-Seen-For"));

        setAttribute("routing.http.xff_header_processing.mode", "preserve");

        assertEquals("10.0.0.1|10.0.0.2", send("10.0.0.1", "10.0.0.2").getHeader("X-Seen-For"));
    }

    @Test
    void otherRepeatedRequestHeadersAllReachTheTarget() {
        startHttpListener();

        Response response = given()
                .baseUri("http://127.0.0.1")
                .port(listenerPort)
                .header("X-Multi", "one")
                .header("X-Multi", "two")
                .get("/headers");

        assertEquals("one|two", response.getHeader("X-Seen-Multi"));
    }

    @Test
    void invalidAttributeValuesAreRejected() {
        modifyAttribute("routing.http.xff_header_processing.mode", "bogus")
                .statusCode(400)
                .body(containsString("InvalidConfigurationRequest"));
        modifyAttribute("routing.http.xff_client_port.enabled", "bogus")
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo("The value of 'routing.http.xff_client_port.enabled'"
                        + " must be 'true' or 'false', but was 'bogus'"));
    }

    private ValidatableResponse modifyAttribute(String key, String value) {
        return given()
                .formParam("Action", "ModifyLoadBalancerAttributes")
                .formParam("LoadBalancerArn", loadBalancerArn)
                .formParam("Attributes.member.1.Key", key)
                .formParam("Attributes.member.1.Value", value)
                .header("Authorization", AUTH)
            .when()
                .post("/")
            .then();
    }

    @Test
    void protoAndPortReplaceWhatTheClientSent() {
        startHttpListener();

        Response response = given()
                .baseUri("http://127.0.0.1")
                .port(listenerPort)
                .header("X-Forwarded-Proto", "https")
                .header("X-Forwarded-Port", "1")
                .get("/headers");

        assertEquals("http", response.getHeader("X-Seen-Proto"));
        assertEquals(String.valueOf(listenerPort), response.getHeader("X-Seen-Port"));
    }

    @Test
    void webSocketHandshakeCarriesTheForwardedHeaders() throws Exception {
        startHttpListener();
        WebSocketClient client = vertx.createWebSocketClient();
        try {
            WebSocket socket = client.connect(new WebSocketConnectOptions()
                            .setHost("127.0.0.1")
                            .setPort(listenerPort)
                            .setURI("/socket")
                            .addHeader("X-Forwarded-For", SPOOFED))
                    .toCompletionStage()
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            MultiMap headers = handshake.get(5, TimeUnit.SECONDS);
            socket.close();

            assertEquals(List.of(SPOOFED + ", " + CLIENT), headers.getAll("X-Forwarded-For"));
            assertEquals("http", headers.get("X-Forwarded-Proto"));
            assertEquals(String.valueOf(listenerPort), headers.get("X-Forwarded-Port"));
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void httpsListenerReportsHttpsToAPlainHttpTarget() throws Exception {
        Certificate certificate = createHttpsListener();
        HttpClient client = vertx.createHttpClient(new HttpClientOptions().setSsl(true).setTrustAll(true)
                .setVerifyHost(false).setForceSni(true));
        try {
            ElbV2TlsReadiness.await(Duration.ofSeconds(10), () -> {
                HttpClientResponse response = httpsForwardedRequest(client);

                assertEquals("https", response.getHeader("X-Seen-Proto"));
                assertEquals(String.valueOf(listenerPort), response.getHeader("X-Seen-Port"));
                assertEquals(CLIENT, response.getHeader("X-Seen-For"));
            });
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            releaseHttpsListener(certificate);
        }
    }

    @Test
    void anUpgradeToHttp2IsNotTakenUpOnAPlainListener() throws Exception {
        // Catches: a plain listener answering "101 Switching Protocols" to an h2c offer, which an Application Load
        // Balancer does not do: it serves HTTP/2 with HTTPS listeners only.
        startHttpListener();
        try (Socket socket = new Socket("127.0.0.1", listenerPort)) {
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET /headers HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + listenerPort + "\r\n"
                    + "Connection: Upgrade, HTTP2-Settings\r\n"
                    + "Upgrade: h2c\r\n"
                    + "HTTP2-Settings: AAMAAABkAAQCAAAAAAIAAAAA\r\n"
                    + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String status = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
            assertTrue(status != null && status.startsWith("HTTP/1.1 200"), "the status line was " + status);
        }
    }

    @Test
    void aCleartextHttp2PrefaceIsNotTakenUpOnAPlainListener() throws Exception {
        // Catches: a plain listener reading the HTTP/2 connection preface and answering with HTTP/2 frames.
        startHttpListener();
        try (Socket socket = new Socket("127.0.0.1", listenerPort)) {
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            String status = reader.readLine();
            assertTrue(status != null && status.split(" ")[1].equals("505"), "the status line was " + status);
            // The connection ends after the answer; a connection left open would time out here.
            reader.lines().toList();
        }
    }

    @Test
    void aPlainListenerAnswersAnUnknownHttpVersionWith505() throws Exception {
        // Catches: a plain listener forwarding a request line whose version is neither HTTP/1.0 nor HTTP/1.1.
        startHttpListener();
        try (Socket socket = new Socket("127.0.0.1", listenerPort)) {
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET /headers HTTP/2.0\r\nHost: 127.0.0.1:" + listenerPort + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            String status = reader.readLine();
            assertTrue(status != null && status.split(" ")[1].equals("505"), "the status line was " + status);
            // The connection ends after the answer; a connection left open would time out here.
            reader.lines().toList();
        }
    }

    @Test
    void anHttp2RequestAndAStreamedAnswerPassUnchangedWithTheForwardedHeaders() throws Exception {
        bodyAndStreamPassUnchanged(HttpVersion.HTTP_2);
    }

    @Test
    void anHttp11RequestAndAStreamedAnswerPassUnchangedWithTheForwardedHeaders() throws Exception {
        bodyAndStreamPassUnchanged(HttpVersion.HTTP_1_1);
    }

    private void bodyAndStreamPassUnchanged(HttpVersion version) throws Exception {
        byte[] payload = randomBytes(1024 * 1024, 21);
        HttpClient client = http2Client(List.of(version));
        Certificate certificate = createHttpsListener();
        try {
            ElbV2TlsReadiness.await(Duration.ofSeconds(10), () -> {
                Exchange exchange = http2Request(client, HttpMethod.POST, "/echo", Buffer.buffer(payload), null);
                HttpClientResponse response = exchange.response();
                assertEquals(version, response.version());
                assertEquals(200, response.statusCode());
                assertEquals("https", response.getHeader("X-Seen-Proto"));
                assertEquals(String.valueOf(listenerPort), response.getHeader("X-Seen-Port"));
                assertEquals(CLIENT, response.getHeader("X-Seen-For"));
                assertEquals(HOST + ":" + listenerPort, response.getHeader("X-Seen-Host"));
                assertArrayEquals(payload, exchange.body().getBytes());
            });
            Exchange slow = http2Request(client, HttpMethod.GET, "/slow", null, null);
            assertEquals(200, slow.response().statusCode());
            assertArrayEquals(slowBody().getBytes(), slow.body().getBytes());
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            releaseHttpsListener(certificate);
        }
    }

    @Test
    void bodiesArriveUnchangedInBothDirectionsOverHttp11() throws Exception {
        bodiesArriveUnchanged(HttpVersion.HTTP_1_1);
    }

    @Test
    void bodiesArriveUnchangedInBothDirectionsOverHttp2() throws Exception {
        bodiesArriveUnchanged(HttpVersion.HTTP_2);
    }

    private void bodiesArriveUnchanged(HttpVersion version) throws Exception {
        HttpClient client = http2Client(List.of(version));
        Certificate certificate = createHttpsListener();
        try {
            for (int size : List.of(1, 8191, 8192, 8193, 16384, 65536, 1048576)) {
                byte[] payload = randomBytes(size, 2000 + size);
                for (boolean slow : List.of(false, true)) {
                    String path = "/body?size=" + size + (slow ? "&slow=1" : "");
                    Exchange[] answered = new Exchange[1];
                    ElbV2TlsReadiness.await(Duration.ofSeconds(10),
                            () -> answered[0] = http2Request(client, HttpMethod.POST, path, Buffer.buffer(payload), null));
                    HttpClientResponse response = answered[0].response();
                    String context = version + " " + size + " slow=" + slow;
                    assertEquals(200, response.statusCode(), context);
                    assertEquals(version, response.version(), context);
                    // The target's own count and digest of what it received: the request leg, checked at the target.
                    assertEquals(String.valueOf(size), response.getHeader("X-Received-Length"), context);
                    assertEquals(sha256(payload), response.getHeader("X-Received-Sha256"), context);
                    // The answer: what the target sent, against what the client got back.
                    Buffer answer = answered[0].body();
                    assertEquals(size, answer.length(), context);
                    assertEquals(response.getHeader("X-Sent-Sha256"), sha256(answer.getBytes()), context);
                }
            }
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            releaseHttpsListener(certificate);
        }
    }

    @Test
    void aWebSocketOnAnHttpsListenerUpgradesWhenTheClientOffersHttp11Only() throws Exception {
        Certificate certificate = createHttpsListener();
        // Without ALPN the client offers no protocol, and the TLS server answers with HTTP/1.1, as a WebSocket needs.
        WebSocketClient client = vertx.createWebSocketClient(new WebSocketClientOptions()
                .setSsl(true).setTrustAll(true).setVerifyHost(false).setUseAlpn(false));
        try {
            ElbV2TlsReadiness.await(Duration.ofSeconds(10), () -> {
                WebSocket socket = client.connect(new WebSocketConnectOptions()
                                .setHost(CLIENT).setPort(listenerPort).setSsl(true).setURI("/socket"))
                        .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
                socket.close();
            });
            MultiMap headers = handshake.get(5, TimeUnit.SECONDS);
            assertEquals("https", headers.get("X-Forwarded-Proto"));
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            releaseHttpsListener(certificate);
        }
    }

    @Test
    void aGrpcTargetGroupAnswersAnHttp2RequestOverAnHttpsListener() throws Exception {
        String httpTargetGroupArn = targetGroupArn;
        HttpClient client = http2Client(List.of(HttpVersion.HTTP_2));
        // The load balancer reaches a gRPC target in HTTP/2, so this target offers it by ALPN.
        HttpServerOptions tlsOptions = new HttpServerOptions().setUseAlpn(true);
        ElbV2TlsTargets.selfSigned(tlsOptions, "backend.example.test");
        HttpServer tlsBackend = vertx.createHttpServer(tlsOptions).requestHandler(request ->
                request.body().onSuccess(body -> request.response()
                        .putHeader("Content-Type", String.valueOf(request.getHeader("Content-Type")))
                        .end(body))).listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        String grpcTargetGroupArn = createGrpcTargetGroup("forwarded-headers-grpc", tlsBackend.actualPort());
        try {
            targetGroupArn = grpcTargetGroupArn;
            registerTarget(grpcTargetGroupArn, "127.0.0.1", tlsBackend.actualPort());
            Certificate certificate = createHttpsListener();
            try {
                ElbV2TlsReadiness.await(Duration.ofSeconds(10), () -> {
                    Exchange exchange = http2Request(client, HttpMethod.POST, "/echo",
                            Buffer.buffer("frame".getBytes(StandardCharsets.US_ASCII)), "application/grpc");
                    HttpClientResponse response = exchange.response();
                    assertEquals(HttpVersion.HTTP_2, response.version());
                    assertEquals(200, response.statusCode());
                    assertEquals("application/grpc", response.getHeader("Content-Type"));
                    assertEquals("frame", exchange.body().toString(StandardCharsets.US_ASCII));
                });
            } finally {
                releaseHttpsListener(certificate);
            }
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            deleteTargetGroup(grpcTargetGroupArn);
            targetGroupArn = httpTargetGroupArn;
            tlsBackend.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    private HttpClient http2Client(List<HttpVersion> alpn) {
        return vertx.createHttpClient(new HttpClientOptions().setSsl(true).setTrustAll(true)
                .setVerifyHost(false).setForceSni(true).setUseAlpn(true).setAlpnVersions(alpn)
                .setProtocolVersion(alpn.getFirst()));
    }

    private record Exchange(HttpClientResponse response, Buffer body) {
    }

    /** The response and its body; the body is read in the same chain, so no chunk arrives before its handler. */
    private Exchange http2Request(HttpClient client, HttpMethod method, String path, Buffer body,
                                  String contentType) throws Exception {
        RequestOptions options = new RequestOptions().setMethod(method)
                .setServer(SocketAddress.inetSocketAddress(listenerPort, CLIENT))
                .setHost(HOST).setPort(listenerPort).setURI(path);
        if (contentType != null) {
            options.addHeader("Content-Type", contentType);
        }
        // The whole exchange runs on one Vert.x context, and the answer's body is read in the same step that
        // receives the response: a chunk that arrives before a handler is set is dropped by Vert.x.
        CompletableFuture<Exchange> answer = new CompletableFuture<>();
        vertx.getOrCreateContext().runOnContext(ignored -> client.request(options)
                .compose(request -> (body == null ? request.send() : request.send(body))
                        .compose(response -> response.body().map(bytes -> new Exchange(response, bytes))))
                .onComplete(outcome -> {
                    if (outcome.succeeded()) {
                        answer.complete(outcome.result());
                    } else {
                        answer.completeExceptionally(outcome.cause());
                    }
                }));
        return answer.get(10, TimeUnit.SECONDS);
    }

    private String createGrpcTargetGroup(String name, int port) {
        return given()
                .formParam("Action", "CreateTargetGroup")
                .formParam("Name", name)
                .formParam("Protocol", "HTTPS")
                .formParam("ProtocolVersion", "GRPC")
                .formParam("Port", port)
                .formParam("TargetType", "ip")
                .formParam("VpcId", "vpc-0a1b2c3d4e5f60718")
                .header("Authorization", AUTH)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract()
                .path("CreateTargetGroupResponse.CreateTargetGroupResult.TargetGroups.member.TargetGroupArn");
    }

    private void streamSlowly(HttpServerResponse response, int chunk) {
        if (chunk == SLOW_CHUNKS) {
            response.end();
            return;
        }
        response.write(Buffer.buffer(SLOW_CHUNK));
        vertx.setTimer(10, ignored -> streamSlowly(response, chunk + 1));
    }

    private static Buffer slowBody() {
        Buffer body = Buffer.buffer();
        for (int chunk = 0; chunk < SLOW_CHUNKS; chunk++) {
            body.appendBytes(SLOW_CHUNK);
        }
        return body;
    }

    private void streamInPieces(HttpServerResponse response, byte[] body, int offset) {
        if (offset >= body.length) {
            response.end();
            return;
        }
        int end = Math.min(body.length, offset + body.length / 4 + 1);
        response.write(Buffer.buffer(Arrays.copyOfRange(body, offset, end)));
        vertx.setTimer(20, ignored -> streamInPieces(response, body, end));
    }

    private static byte[] bodyBytes(int size) {
        return randomBytes(size, 1000 + size);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] randomBytes(int length, long seed) {
        byte[] bytes = new byte[length];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    /** An HTTPS listener with a self-signed certificate for the name the test calls it by. */
    private Certificate createHttpsListener() throws Exception {
        CertificateGenerator.GeneratedCertificate pair = new CertificateGenerator().generateSelfSignedCertificate(
                "forwarded.elb.invalid", List.of(), KeyAlgorithm.RSA_2048);
        Certificate certificate = acmService.importCertificate(pair.certificatePem(), pair.privateKeyPem(),
                null, null, Map.of(), REGION);
        listenerArn = given()
                .formParam("Action", "CreateListener")
                .formParam("LoadBalancerArn", loadBalancerArn)
                .formParam("Protocol", "HTTPS")
                .formParam("Port", String.valueOf(listenerPort))
                .formParam("SslPolicy", "ELBSecurityPolicy-TLS13-1-2-2021-06")
                .formParam("Certificates.member.1.CertificateArn", certificate.getArn())
                .formParam("DefaultActions.member.1.Type", "forward")
                .formParam("DefaultActions.member.1.TargetGroupArn", targetGroupArn)
                .header("Authorization", AUTH)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract()
                .path("CreateListenerResponse.CreateListenerResult.Listeners.member.ListenerArn");
        return certificate;
    }

    private void releaseHttpsListener(Certificate certificate) throws Exception {
        deleteListener(listenerArn);
        listenerArn = null;
        await().atMost(Duration.ofSeconds(5))
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .untilAsserted(() -> acmService.deleteCertificate(certificate.getArn(), REGION));
    }

    private HttpClientResponse httpsForwardedRequest(HttpClient client) throws Exception {
        return client.request(new RequestOptions()
                        .setMethod(HttpMethod.GET)
                        .setServer(SocketAddress.inetSocketAddress(listenerPort, "127.0.0.1"))
                        .setHost("forwarded.elb.invalid")
                        .setPort(listenerPort)
                        .setURI("/headers"))
                .compose(HttpClientRequest::send)
                .toCompletionStage()
                .toCompletableFuture()
                .get(2, TimeUnit.SECONDS);
    }
}
