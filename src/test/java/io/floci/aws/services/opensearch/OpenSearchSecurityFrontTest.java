package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamEnforcementFilter.CallerRefusal;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.IamService.OwnedSecretKey;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.AwsRequestSigner;
import io.floci.aws.testutil.FreePorts;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.RequestOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

// Binds ephemeral ports for a node and its front.
@ResourceLock(ParallelLocks.PORTS)
class OpenSearchSecurityFrontTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String USER_KEY = "AKIAUSERKEY000000001";
    private static final String USER_SECRET = "user-secret";
    private static final String USER_ARN = "arn:aws:iam::123456789012:user/alice";
    private static final String SESSION_KEY = "ASIASESSIONKEY000001";
    private static final String SESSION_SECRET = "session-secret";
    private static final String ROLE_ARN = "arn:aws:iam::123456789012:role/LambdaRole";
    private static final byte[] KEY_BYTES = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
    private static final String KEY = Base64.getEncoder().encodeToString(KEY_BYTES);
    private static final int MAX_BODY = 64;

    private final IamService iamService = mock(IamService.class);
    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private final OpenSearchDomainAccess access = new OpenSearchDomainAccess(iamService, enforcement,
            mock(CallerCallAuthorizer.class), mock(IamConditionContextResolver.class));
    private final AtomicReference<String> nodeSaw = new AtomicReference<>();
    private final AtomicReference<MultiMap> nodeHeaders = new AtomicReference<>();
    private Vertx vertx;
    private HttpClient client;
    private OpenSearchSecurityFront front;

    private record Answered(int status, String body) {
    }

    @BeforeEach
    void setUp() throws Exception {
        when(iamService.findSecretKeyInAnyAccount(USER_KEY, null))
                .thenReturn(Optional.of(new OwnedSecretKey(USER_SECRET, ACCOUNT)));
        when(iamService.resolveCallerArns(USER_KEY)).thenReturn(Optional.of(new CallerArns(USER_ARN, USER_ARN,
                CallerArns.TYPE_USER, "AIDAEXAMPLE", "alice", false, Map.of())));
        when(iamService.findSecretKeyInAnyAccount(SESSION_KEY, "token"))
                .thenReturn(Optional.of(new OwnedSecretKey(SESSION_SECRET, ACCOUNT)));
        when(iamService.resolveCallerArns(SESSION_KEY)).thenReturn(Optional.of(new CallerArns(
                "arn:aws:sts::123456789012:assumed-role/LambdaRole/fn", ROLE_ARN, CallerArns.TYPE_ASSUMED_ROLE,
                "AROAEXAMPLE:fn", null, false, Map.of())));

        vertx = Vertx.vertx();
        int nodePort = vertx.createHttpServer().requestHandler(request -> request.body().onSuccess(body -> {
            nodeSaw.set(request.method() + " " + request.uri() + " " + body);
            nodeHeaders.set(MultiMap.caseInsensitiveMultiMap().addAll(request.headers()));
            request.response().setStatusCode(201).end("indexed");
        })).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS).actualPort();
        front = frontOf(vertx, "secured", "http://127.0.0.1:" + nodePort);
        front.start(0);
        client = vertx.createHttpClient();
    }

    @AfterEach
    void tearDown() throws Exception {
        front.stop();
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    /** A front that fails to open on a later address, even by throwing, leaves none of the earlier ones listening. */
    @Test
    void aFrontThatFailsToOpenOnALaterAddressClosesTheEarlierOnes() throws Exception {
        Vertx failing = spy(vertx);
        doAnswer(invocation -> {
            HttpServerOptions options = invocation.getArgument(0);
            if ("127.0.0.2".equals(options.getHost())) {
                throw new IllegalStateException("cannot open on 127.0.0.2");
            }
            return invocation.callRealMethod();
        }).when(failing).createHttpServer(any(HttpServerOptions.class));
        OpenSearchSecurityFront throwing = frontOf(failing, "secured", "http://127.0.0.1:1");
        int port = FreePorts.anyInterfacePort();

        assertThrows(RuntimeException.class, () -> throwing.start(port, List.of("127.0.0.1", "127.0.0.2")));

        awaitRefused("127.0.0.1", port);
    }

    /** Built outside CDI, the front is on loopback, never every address as it was. */
    @Test
    void aFrontStartedOnItsPortAloneListensOnLoopbackOnly() {
        assertTrue(accepts("127.0.0.1", front.port()));
        assertFalse(accepts("127.0.0.2", front.port()), "another address of this host must not reach the front");
    }

    @Test
    void aFrontListensOnEveryAddressItIsGivenOnOnePort() throws Exception {
        OpenSearchSecurityFront both = frontOf(vertx, "both", "http://127.0.0.1:1");
        both.start(0, List.of("127.0.0.1", "127.0.0.2"));
        try {
            assertTrue(accepts("127.0.0.1", both.port()));
            assertTrue(accepts("127.0.0.2", both.port()));
            assertFalse(accepts("127.0.0.3", both.port()));
        } finally {
            both.stop();
        }
        // A closed listener's socket can outlive its close by a moment, as under load: wait for it, as the test above
        // does, rather than probe the address closed last within microseconds. One left open still fails after 5 s.
        awaitRefused("127.0.0.1", both.port());
        awaitRefused("127.0.0.2", both.port());
    }

    /**
     * A front serves only the connections its admission admits: one it refuses is closed with nothing sent, on the
     * address it arrived at, and the request it carried is never read.
     */
    @Test
    void aFrontServesOnlyTheConnectionsItsAdmissionAdmits() throws Exception {
        AtomicReference<String> arrivedAt = new AtomicReference<>();
        OpenSearchSecurityFront guarded = frontOf(vertx, "guarded", "http://127.0.0.1:1");
        guarded.start(0, List.of("127.0.0.1"), refusing(arrivedAt));
        try {
            assertEquals(-1, firstByteAnswered(guarded.port()), "a refused connection gets no answer");
            assertEquals("127.0.0.1", arrivedAt.get());
        } finally {
            guarded.stop();
        }
    }

    /** The server a front makes when it tries a held port again is behind its admission, as the first one is. */
    @Test
    void aFrontThatListenedOnALaterTryServesOnlyTheConnectionsItsAdmissionAdmits() throws Exception {
        AtomicReference<String> arrivedAt = new AtomicReference<>();
        OpenSearchSecurityFront guarded = frontOf(vertx, "guarded", "http://127.0.0.1:1");
        ServerSocket held = new ServerSocket();
        held.bind(new InetSocketAddress("127.0.0.1", 0));
        int port = held.getLocalPort();
        long heldAt = System.nanoTime();
        Thread release = new Thread(() -> {
            try {
                Thread.sleep(300);
                held.close();
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        release.start();
        try {
            guarded.start(port, List.of("127.0.0.1"), refusing(arrivedAt));

            assertTrue(System.nanoTime() - heldAt >= TimeUnit.MILLISECONDS.toNanos(300),
                    "the front listened only once the port was let go");
            assertEquals(-1, firstByteAnswered(port), "a refused connection gets no answer");
            assertEquals("127.0.0.1", arrivedAt.get());
        } finally {
            guarded.stop();
            release.join();
            held.close();
        }
    }

    /**
     * A front started on the port of the one it replaces listens even while that port is still held a moment: the
     * operating system can keep a closed listener's socket briefly after its front's stop returned, as under load.
     */
    @Test
    void aFrontListensOnAPortStillHeldAMomentByTheOneBeforeIt() throws Exception {
        OpenSearchSecurityFront next = frontOf(vertx, "next", "http://127.0.0.1:1");
        ServerSocket held = new ServerSocket();
        held.bind(new InetSocketAddress("127.0.0.1", 0));
        int port = held.getLocalPort();
        long heldAt = System.nanoTime();
        Thread release = new Thread(() -> {
            try {
                Thread.sleep(300);
                held.close();
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        release.start();
        try {
            next.start(port, List.of("127.0.0.1"));

            assertTrue(System.nanoTime() - heldAt >= TimeUnit.MILLISECONDS.toNanos(300),
                    "the front listened only once the port was let go");
            assertEquals(port, next.port());
            assertTrue(accepts("127.0.0.1", port));
            assertFalse(accepts("127.0.0.2", port),
                    "the server of the later try is on the front's address alone");
        } finally {
            next.stop();
            release.join();
            held.close();
        }
    }

    /** A port held by something else for good still fails the start, once the retries are spent. */
    @Test
    void aFrontOnAPortHeldForGoodStillFailsToStart() throws Exception {
        try (ServerSocket held = new ServerSocket()) {
            held.bind(new InetSocketAddress("127.0.0.1", 0));
            OpenSearchSecurityFront next = frontOf(vertx, "next", "http://127.0.0.1:1");

            assertThrows(IllegalStateException.class, () -> next.start(held.getLocalPort(), List.of("127.0.0.1")));
        }
    }

    /** An admission that refuses every connection, noting the address each arrived at. */
    private static ConnectionAdmission refusing(AtomicReference<String> arrivedAt) {
        return new ConnectionAdmission() {
            @Override
            public Verdict verdict(InetAddress local, InetAddress peer) {
                arrivedAt.set(local.getHostAddress());
                return Verdict.REFUSE;
            }

            @Override
            public boolean admits(InetAddress local, InetAddress peer) {
                return false;
            }
        };
    }

    /** The first byte a front on loopback answers a request with, or -1 when it closes the connection unanswered. */
    private static int firstByteAnswered(int port) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: front\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            try {
                return socket.getInputStream().read();
            } catch (SocketTimeoutException unanswered) {
                throw unanswered;
            } catch (IOException reset) {
                return -1;
            }
        }
    }

    private static void awaitRefused(String address, int port) throws InterruptedException {
        for (int attempt = 0; attempt < 100 && accepts(address, port); attempt++) {
            Thread.sleep(50);
        }
        assertFalse(accepts(address, port), address + ":" + port + " still accepts once the front stopped");
    }

    private static boolean accepts(String address, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), 1000);
            return true;
        } catch (IOException refused) {
            return false;
        }
    }

    @Test
    void aRequestAnIamUserSignedReachesTheNodeAsThatUser() throws Exception {
        String body = "{\"title\":\"one\"}";

        Answered answer = send(HttpMethod.PUT, "/books/_doc/1?refresh=true", body,
                signed(AwsRequestSigner.signedAs(USER_KEY, USER_SECRET, "es").inRegion(REGION), "PUT",
                        "/books/_doc/1?refresh=true", body));

        assertEquals(201, answer.status());
        assertEquals("indexed", answer.body());
        assertEquals("PUT /books/_doc/1?refresh=true " + body, nodeSaw.get());
        JsonNode claims = claims(nodeHeaders.get().get("Authorization"));
        assertEquals(USER_ARN, claims.path("sub").asString());
        assertTrue(claims.path("roles").isMissingNode());
    }

    @Test
    void aRequestARoleSessionSignedReachesTheNodeAsTheRoleWithoutItsSessionToken() throws Exception {
        Answered answer = send(HttpMethod.GET, "/_cluster/health", "", signed(AwsRequestSigner.signedAs(SESSION_KEY,
                SESSION_SECRET, "es").inRegion(REGION).withSessionToken("token"), "GET", "/_cluster/health", ""));

        assertEquals(201, answer.status());
        JsonNode claims = claims(nodeHeaders.get().get("Authorization"));
        assertEquals(ROLE_ARN, claims.path("sub").asString());
        assertEquals(ROLE_ARN, claims.path("roles").path(0).asString());
        assertNull(nodeHeaders.get().get("X-Amz-Security-Token"));
    }

    @Test
    void aPresignedRequestReachesTheNodeAsItsSignerWithoutTheSignaturesParameters() throws Exception {
        URI presigned = AwsRequestSigner.signedAs(SESSION_KEY, SESSION_SECRET, "es").inRegion(REGION).presignedUri(
                "GET", URI.create("http://127.0.0.1:" + front.port() + "/_cluster/health"),
                Map.of("pretty", "true", "X-Amz-Security-Token", "token"), new byte[0]);

        Answered answer = send(HttpMethod.GET, presigned.getRawPath() + "?" + presigned.getRawQuery(), "", Map.of());

        assertEquals(201, answer.status());
        assertEquals("GET /_cluster/health?pretty=true ", nodeSaw.get());
        assertEquals(ROLE_ARN, claims(nodeHeaders.get().get("Authorization")).path("sub").asString());
    }

    @Test
    void aTokenAClientPresentsDoesNotReachTheNode() throws Exception {
        String captured = OpenSearchSecurityPlugin.token(KEY, new CallerArns(USER_ARN, USER_ARN, CallerArns.TYPE_USER,
                "AIDAEXAMPLE", "alice", false, Map.of()), Instant.now());

        send(HttpMethod.GET, "/", "", Map.of("Authorization", "bearer " + captured));

        assertNull(nodeHeaders.get().get("Authorization"), "the node takes only the tokens the front signs");
    }

    @Test
    void aRequestWithoutAGoodSignatureForEsInTheDomainsRegionGoesOnAsSent() throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString("master:pass".getBytes(StandardCharsets.UTF_8));
        send(HttpMethod.GET, "/", "", Map.of("Authorization", basic));
        assertEquals(basic, nodeHeaders.get().get("Authorization"), "HTTP basic, for the plugin's user database");

        Map<String, AwsRequestSigner> refused = Map.of(
                "a stale secret", AwsRequestSigner.signedAs(USER_KEY, "wrong", "es").inRegion(REGION),
                "another Region", AwsRequestSigner.signedAs(USER_KEY, USER_SECRET, "es").inRegion("us-west-2"),
                "another service", AwsRequestSigner.signedAs(USER_KEY, USER_SECRET, "s3").inRegion(REGION));
        for (Map.Entry<String, AwsRequestSigner> signer : refused.entrySet()) {
            Map<String, String> headers = signed(signer.getValue(), "GET", "/", "");
            send(HttpMethod.GET, "/", "", headers);
            assertEquals(headers.get("Authorization"), nodeHeaders.get().get("Authorization"), signer.getKey());
        }
    }

    @Test
    void aSignatureThatDoesNotCoverTheBodySentGoesOnAsSent() throws Exception {
        Map<String, String> headers = signed(AwsRequestSigner.signedAs(USER_KEY, USER_SECRET, "es").inRegion(REGION),
                "POST", "/books/_search", "{\"size\":1}");

        send(HttpMethod.POST, "/books/_search", "{\"size\":1000}", headers);

        assertEquals(headers.get("Authorization"), nodeHeaders.get().get("Authorization"));
    }

    @Test
    void aBodyOverTheLimitIsRefusedWithoutReachingTheNode() throws Exception {
        Answered answer = send(HttpMethod.POST, "/_bulk", "x".repeat(MAX_BODY + 1), Map.of());

        assertEquals(413, answer.status());
        assertNull(nodeSaw.get());
        assertFalse(answer.body().contains("indexed"));
    }

    /** The access policy decides first, and fine-grained access control decides on what it lets in. */
    @Test
    void underEnforcementTheNodeSeesOnlyWhatTheDomainsAccessPolicyLetsIn() throws Exception {
        String arn = domainArn("secured");
        String basic = "Basic " + Base64.getEncoder().encodeToString("master:pass".getBytes(StandardCharsets.UTF_8));
        AwsRequestSigner alice = AwsRequestSigner.signedAs(USER_KEY, USER_SECRET, "es").inRegion(REGION);
        when(enforcement.enforces()).thenReturn(true);
        when(enforcement.anonymousCallerDecision(eq("es:ESHttpGet"), eq(arn + "/_search"), any(), any()))
                .thenReturn(ResourcePolicyDecision.NEUTRAL, ResourcePolicyDecision.EXPLICIT_DENY,
                        ResourcePolicyDecision.ALLOW);
        when(enforcement.signedCallerRefusal(startsWith("AWS4-HMAC-SHA256 Credential=" + USER_KEY + "/"),
                eq("es:ESHttpGet"), eq(arn + "/_search"), any(), any()))
                .thenReturn(Optional.of(new CallerRefusal(USER_ARN, "for a reason", "unused")))
                .thenReturn(Optional.empty());

        for (String reason : List.of("because no resource-based policy allows the es:ESHttpGet action",
                "with an explicit deny in a resource-based policy")) {
            assertEquals(new Answered(403, "{\"Message\":\"User: anonymous is not authorized to perform: es:ESHttpGet "
                    + reason + "\"}"), send(HttpMethod.GET, "/_search", "", Map.of("Authorization", basic)));
        }
        assertEquals(new Answered(403, "{\"Message\":\"User: " + USER_ARN + " is not authorized to perform:"
                + " es:ESHttpGet for a reason\"}"),
                send(HttpMethod.GET, "/_search", "", signed(alice, "GET", "/_search", "")));
        assertEquals(403, send(HttpMethod.GET, "/_search", "", signed(alice.withSecret("wrong"), "GET", "/_search", ""))
                .status(), "a signature that doesn't hold is nobody's");
        assertNull(nodeSaw.get());

        assertEquals(201, send(HttpMethod.GET, "/_search", "", Map.of("Authorization", basic)).status());
        assertEquals(basic, nodeHeaders.get().get("Authorization"));
        assertEquals(201, send(HttpMethod.GET, "/_search", "", signed(alice, "GET", "/_search", "")).status());
        assertEquals(USER_ARN, claims(nodeHeaders.get().get("Authorization")).path("sub").asString());
    }

    /** The policy decides on the path without empty segments, and the node is asked for that very path. */
    @Test
    void underEnforcementTheNodeIsAskedForThePathThatWasDecidedAndOtherwiseForTheOneSent() throws Exception {
        String sent = "//books//_search/?q=a//b";
        AwsRequestSigner alice = AwsRequestSigner.signedAs(USER_KEY, USER_SECRET, "es").inRegion(REGION);
        List<Map<String, String>> callers = List.of(Map.of(), signed(alice, "GET", sent, ""));
        for (Map<String, String> headers : callers) {
            assertEquals(201, send(HttpMethod.GET, sent, "", headers).status());
            assertEquals("GET " + sent + " ", nodeSaw.getAndSet(null));
        }

        String decided = domainArn("secured") + "/books/_search";
        when(enforcement.enforces()).thenReturn(true);
        when(enforcement.anonymousCallerDecision(eq("es:ESHttpGet"), eq(decided), any(), any()))
                .thenReturn(ResourcePolicyDecision.ALLOW);
        when(enforcement.signedCallerRefusal(any(), eq("es:ESHttpGet"), eq(decided), any(), any()))
                .thenReturn(Optional.empty());
        for (Map<String, String> headers : callers) {
            assertEquals(201, send(HttpMethod.GET, sent, "", headers).status());
            assertEquals("GET /books/_search?q=a//b ", nodeSaw.getAndSet(null));
        }
    }

    @Test
    void aRequestWhoseAccessCannotBeDecidedDoesNotReachTheNode() throws Exception {
        when(enforcement.enforces()).thenReturn(true);
        when(enforcement.anonymousCallerDecision(any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("unreadable policy"));

        assertEquals(500, send(HttpMethod.GET, "/_search", "", Map.of()).status());
        assertNull(nodeSaw.get());
    }

    private OpenSearchSecurityFront frontOf(Vertx on, String domainName, String node) {
        return new OpenSearchSecurityFront(on, iamService, access, Clock.systemUTC(), domainArn(domainName), KEY, node,
                MAX_BODY);
    }

    private static String domainArn(String domainName) {
        return "arn:aws:es:" + REGION + ":" + ACCOUNT + ":domain/" + domainName;
    }

    private Map<String, String> signed(AwsRequestSigner signer, String method, String pathAndQuery, String body)
            throws Exception {
        return new HashMap<>(signer.headersFor(method, URI.create("http://127.0.0.1:" + front.port() + pathAndQuery),
                Map.of(), body.getBytes(StandardCharsets.UTF_8)));
    }

    private Answered send(HttpMethod method, String uri, String body, Map<String, String> headers) throws Exception {
        return client.request(new RequestOptions().setHost("127.0.0.1").setPort(front.port()).setMethod(method)
                        .setURI(uri))
                .compose(request -> {
                    headers.forEach(request::putHeader);
                    return request.send(Buffer.buffer(body));
                })
                .compose((HttpClientResponse response) -> response.body()
                        .map(answer -> new Answered(response.statusCode(), answer.toString())))
                .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    // The claims of a token the front signed with the domain's key; fails on any other.
    private static JsonNode claims(String authorization) throws Exception {
        assertTrue(authorization.startsWith("Bearer "), authorization);
        String[] parts = authorization.substring("Bearer ".length()).split("\\.");
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(KEY_BYTES, "HmacSHA256"));
        assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(
                mac.doFinal((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII))), parts[2]);
        return JacksonConfig.jsonMapper().readTree(Base64.getUrlDecoder().decode(parts[1]));
    }
}
