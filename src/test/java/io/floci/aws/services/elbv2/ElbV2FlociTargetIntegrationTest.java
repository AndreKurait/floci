package io.floci.aws.services.elbv2;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.ForwardedHeaderRelay;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.apigatewayv2.HttpProxyApiFixtures;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.testing.AlbFixtures;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RawHttpResponse;
import io.floci.aws.testing.S3EnforceAuthProfile;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.HttpClientConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.specification.RequestSpecification;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.http.UpgradeRejectedException;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.IntegrationType;
import software.amazon.awssdk.services.apigatewayv2.model.ProtocolType;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.CreateListenerRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.RewriteConfig;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.RuleTransform;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A target that Floci serves sees the request the load balancer makes, also where Floci trusts a reverse proxy on its
 * own host: not what the client's request says of one.
 */
@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
@ResourceLock(ParallelLocks.PORTS)
class ElbV2FlociTargetIntegrationTest {

    /** Not the trusted proxy's address, so the load balancer names it as the client's. */
    private static final String CLIENT = "127.0.0.3";
    private static final String FORWARDED_FOR = "192.0.2.7";
    private static final String LOOPBACK = "127.0.0.1";
    /** A page of Floci that is served to everybody and, unlike an API, reads no path of its own. */
    private static final String PAGE = "/_localstack/health";

    @Inject
    Vertx vertx;

    @Inject
    AcmService acm;

    @Inject
    ElbV2Service targets;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final BlockingQueue<Headers> received = new LinkedBlockingQueue<>();
    private final String name = "floci-target-" + UUID.randomUUID().toString().substring(0, 8);
    private final String host = name + ".example.test";
    private final AtomicReference<String> target = new AtomicReference<>();
    private ElasticLoadBalancingV2Client elb;
    private String loadBalancer;
    private String listener;
    private String targetGroup;
    private int listenerPort;

    @BeforeEach
    void createLoadBalancer() throws IOException {
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), "test", Region.US_EAST_1);
        cleanup.register(elb::close);
        loadBalancer = AlbFixtures.createLoadBalancer(name);
        cleanup.register(() -> AlbFixtures.deleteLoadBalancer(loadBalancer));
        listenerPort = FreePorts.anyInterfacePort();
    }

    /** The API says in {@code Forwarded} what it saw, its own caller last. */
    @ParameterizedTest
    @ValueSource(strings = {LOOPBACK, "0.0.0.0"})
    void anApiSeesTheLoadBalancersAddressAndItsBackendTheClients(String target) throws Exception {
        String path = api();
        listen("HTTP1", target, RestAssured.port);

        from(CLIENT).get(path).then().statusCode(200);

        String forwarded = received().getFirst("Forwarded");
        assertTrue(forwarded.startsWith("for=" + FORWARDED_FOR + ",for=" + CLIENT + ",for=127.0.0.1;"), forwarded);
    }

    /** Over HTTP/2 the headers don't come back where Floci trusts a proxy. */
    @Test
    void anApiBehindAnHttp2TargetGroupSeesTheLoadBalancersAddressAlone() throws Exception {
        String path = api();
        listen("HTTP2", LOOPBACK, RestAssured.port);

        assertEquals(200, overHttp2(path));

        String forwarded = received().getFirst("Forwarded");
        assertTrue(forwarded.startsWith("for=127.0.0.1;"), forwarded);
        assertTrue(forwarded.endsWith(";proto=http"), forwarded);
    }

    @Test
    void aWebSocketApiSeesTheLoadBalancersAddress() throws Exception {
        String api = webSocketApi();
        listen("HTTP1", LOOPBACK, RestAssured.port);
        WebSocketClient client = vertx.createWebSocketClient();
        try {
            await(client.connect(new WebSocketConnectOptions().setHost("127.0.0.1").setPort(listenerPort)
                    .setURI(api).putHeader("X-Forwarded-For", FORWARDED_FOR)));

            assertEquals("127.0.0.1", received().getFirst("X-Source"));
        } finally {
            await(client.close());
        }
    }

    @Test
    void anotherTargetGetsTheHeadersAsTheyAre() throws Exception {
        listen("HTTP1", LOOPBACK, backend());

        from(CLIENT).get("/orders").then().statusCode(200);

        Headers headers = received();
        assertEquals(FORWARDED_FOR + ", " + CLIENT, headers.getFirst("X-Forwarded-For"));
        assertEquals("http", headers.getFirst("X-Forwarded-Proto"));
        assertFalse(headers.containsKey(ForwardedHeaderRelay.HEADER), headers::toString);
    }

    /** A page that a rule wants a sign-in for is not answered to a request for which another rule was chosen. */
    @Test
    void aRuleHoldsForThePageFlociAnswers() throws Exception {
        String api = api("/orders/page");
        String page = api + "/orders/page";
        listen("HTTP1", LOOPBACK, RestAssured.port);
        signIn(page);

        Map<String, Integer> expected = Map.of(page, 401, api + "/orders/p%61ge", 401, page + ";v=1", 404);
        Map<String, Integer> answers = new HashMap<>();
        for (String path : expected.keySet()) {
            answers.put(path, asSent(path));
        }

        assertEquals(expected, answers);
        for (String path : List.of("/" + page, api + "//orders/page", api + "/orders%2Fpage",
                api + "/a%2F..%2Forders/page")) {
            assertRefused(path);
        }
        assertTrue(received.isEmpty(), received::toString);
    }

    @Test
    void aPathIsServedWhereItsRuleIsTheSameForThePageFlociAnswers() throws Exception {
        String api = api("/orders/page");
        listen("HTTP1", LOOPBACK, RestAssured.port);
        signIn("/elsewhere/*");

        for (String path : List.of(api + "/orders/page", "/" + api + "//orders/page", api + "/orders%2Fpage")) {
            assertEquals(200, asSent(path), path);
            received();
        }
    }

    /** Unlike a rule's reading, Floci's joins repeated slashes before the dot segments go. */
    @Test
    void aRuleHoldsForThePageFlociAnswersToAPathWithDotSegments() throws Exception {
        listen("HTTP1", LOOPBACK, RestAssured.port);
        assertEquals(200, asSent(PAGE));
        signIn(PAGE);

        assertEquals(401, asSent(PAGE));
        assertEquals(401, asSent("/a/.." + PAGE));
        assertRefused("/a//b/../.." + PAGE);
    }

    @Test
    void aRuleThatForwardsDoesNotStandForAPageWithAnother() throws Exception {
        listen("HTTP1", LOOPBACK, RestAssured.port);
        forward("/open/*");
        signIn("/*", 2);

        assertEquals(401, asSent(PAGE));
        assertRefused("/open//a/../.." + PAGE);
    }

    @Test
    void aRuleHoldsForTheWebSocketApiFlociAnswers() throws Exception {
        String api = webSocketApi();
        listen("HTTP1", LOOPBACK, RestAssured.port);
        signIn(api);

        assertEquals(401, refusedHandshake(api));
        assertEquals(400, refusedHandshake("/a//b/../.." + api));
        assertEquals(400, refusedHandshake("/" + api));
        assertTrue(received.isEmpty(), received::toString);
    }

    /** A rewrite sees the path as it was sent, and Floci what the rewrite made of it. */
    @Test
    void aRewrittenPathIsServedWhenItNamesOnePage() throws Exception {
        listen("HTTP1", LOOPBACK, RestAssured.port);
        forward("/shop/*", "^/shop/(?:find\\?page=)?(.*)$", "/$1");

        for (String path : List.of("/shop" + PAGE, "/shop/a/.." + PAGE, "/shop/" + PAGE,
                "/shop/find?page=" + PAGE.substring(1))) {
            assertEquals(200, asSent(path), path);
        }
        for (String path : List.of("/shop/a%2F.." + PAGE, "/shop/find?page=a%2F.." + PAGE,
                "/shop/find?page=a//b/../.." + PAGE, "/shop/a/../../shop" + PAGE, "/a/../shop" + PAGE)) {
            assertRefused(path);
        }
    }

    /** The expression sees the path as the client sent it, the rule's condition the normalized one. */
    @Test
    void aPathIsRefusedWhenItsDotSegmentsChangeWhatTheRewriteMakesOfIt() throws Exception {
        listen("HTTP1", LOOPBACK, RestAssured.port);
        forward("/_localstack/*", "^/_localstack/(.*)$", "/rewritten/$1");

        assertNotEquals(200, asSent(PAGE));
        assertRefused("/a/.." + PAGE);
        assertRefused("/_localstack/a/../.." + PAGE);
    }

    /** The answer does not depend on the listener's other rules. */
    @Test
    void aPathOfMoreThanOnePageIsRefusedAlsoWhereTheListenerHasItsDefaultRuleAlone() throws Exception {
        listen("HTTP1", LOOPBACK, RestAssured.port);

        for (String path : List.of(PAGE, "/a/.." + PAGE, "/" + PAGE)) {
            assertEquals(200, asSent(path), path);
        }
        for (String path : List.of("/a%2F.." + PAGE, "/a//b/../.." + PAGE, "/a/%2E%2E" + PAGE,
                "/a/b%2Fc/../%2E/.." + PAGE)) {
            assertRefused(path);
        }
    }

    @Test
    void anotherTargetGetsThePathAsTheClientSentIt() throws Exception {
        listen("HTTP1", LOOPBACK, backend());
        signIn("/shop/orders/*");

        for (String path : List.of("/shop/orders;v=1/a%3Bb?sort=a;b", "/shop//orders/page", "/shop/orders%2Fpage",
                "/shop/a%2F..%2Forders/page", "/shop/a//b/../../orders/page")) {
            assertEquals(200, asSent(path), path);
            assertEquals(path, target.get());
        }
    }

    /** U+0085 ends a line for Java, and a client can send it as one byte. */
    @Test
    void aRulesWildcardStandsForEveryCharacterOfAPath() throws Exception {
        listen("HTTP1", LOOPBACK, backend());
        signIn("/orders/*");

        for (String page : List.of("/orders/page", "/orders/\u0085page", "/orders/%0Apage", "/orders/%C2%85page")) {
            assertEquals(401, asSent(page), page);
        }

        assertTrue(received.isEmpty(), received::toString);
    }

    @Test
    void aTargetOfNoFormOfTheHttpSpecificationIsRefusedForEveryTarget() throws Exception {
        listen("HTTP1", LOOPBACK, backend());

        for (String target : List.of("/shop#a", "shop", "a://" + host + "/shop", "https://" + host + "/shop",
                "HTTP://" + host + "/shop", "http://" + host + "?a=/shop")) {
            assertRefused(target);
        }
        assertEquals(400, RawHttpResponse.handshake(listenerPort, "/shop#a"));
        assertTrue(received.isEmpty(), "the endpoint received one");
        assertEquals(200, asSent("http://" + host + "/shop"));
    }

    /** The path of a WebSocket API of this Floci, whose backend keeps the headers of a handshake. */
    private String webSocketApi() throws IOException {
        ApiGatewayV2Client apis = AwsTestClients.create(ApiGatewayV2Client.builder(), "test", Region.US_EAST_1);
        cleanup.register(apis::close);
        String uri = "http://127.0.0.1:" + backend() + "/connect";
        String api = apis.createApi(request -> request.name(name).protocolType(ProtocolType.WEBSOCKET)
                .routeSelectionExpression("$request.body.action")).apiId();
        cleanup.register(() -> apis.deleteApi(request -> request.apiId(api)));
        String integration = apis.createIntegration(request -> request.apiId(api)
                .integrationType(IntegrationType.HTTP_PROXY).integrationMethod("POST").integrationUri(uri)
                .requestParameters(Map.of("integration.request.header.X-Source", "context.identity.sourceIp")))
                .integrationId();
        apis.createRoute(request -> request.apiId(api).routeKey("$connect").target("integrations/" + integration));
        apis.createStage(request -> request.apiId(api).stageName("prod"));
        return "/ws/" + api + "/prod";
    }

    /** The path of an HTTP API of this Floci, whose backend keeps the headers for {@link #received}. */
    private String api() throws IOException {
        return api("/orders") + "/orders";
    }

    /** The path of the stage of such an API, whose one route is {@code route}. */
    private String api(String route) throws IOException {
        String api = HttpProxyApiFixtures.createProxyApi(name, "", "prod", backend(), route);
        cleanup.register(() -> given().when().delete("/v2/apis/" + api).then().statusCode(204));
        return "/execute-api/" + api + "/prod";
    }

    /**
     * A listener with one target. AWS takes an HTTP/2 target behind HTTPS alone. The service gets the target as from a
     * rollback, as RegisterTargets takes no wildcard address.
     */
    private void listen(String targetVersion, String address, int port) throws Exception {
        String group = elb.createTargetGroup(created -> created.name(name).protocol("HTTP")
                .protocolVersion(targetVersion).port(port).targetType("ip").vpcId("vpc-local")
                .healthCheckPath(AlbFixtures.HEALTH_CHECK_PATH)).targetGroups().getFirst().targetGroupArn();
        cleanup.register(() -> AlbFixtures.deleteTargetGroup(group));
        targetGroup = group;
        TargetDescription registered = new TargetDescription();
        registered.setId(address);
        registered.setPort(port);
        targets.registerTargets("us-east-1", group, List.of(registered));
        CreateListenerRequest.Builder request = CreateListenerRequest.builder().loadBalancerArn(loadBalancer)
                .port(listenerPort).protocol("HTTP")
                .defaultActions(action -> action.type("forward").targetGroupArn(group));
        if ("HTTP2".equals(targetVersion)) {
            CertificateGenerator.GeneratedCertificate pair = new CertificateGenerator()
                    .generateSelfSignedCertificate(host, List.of(), KeyAlgorithm.RSA_2048);
            String certificate = acm.importCertificate(pair.certificatePem(), pair.privateKeyPem(), null, null,
                    Map.of(), "us-east-1").getArn();
            cleanup.register(() -> acm.deleteCertificate(certificate, "us-east-1"));
            request.protocol("HTTPS").certificates(used -> used.certificateArn(certificate));
        }
        String arn = elb.createListener(request.build()).listeners().getFirst().listenerArn();
        cleanup.register(() -> AlbFixtures.deleteListener(arn));
        listener = arn;
        AlbFixtures.awaitListenerSocket(listenerPort);
    }

    /** Gives the listener a rule for {@code path} that wants a sign-in, as a rollback does on a plain HTTP listener. */
    private void signIn(String path) {
        signIn(path, 1);
    }

    private void signIn(String path, int priority) {
        String rule = elb.createRule(request -> request.listenerArn(listener).priority(priority)
                .conditions(condition -> condition.field("path-pattern").values(path))
                .actions(action -> action.type("fixed-response").fixedResponseConfig(answer -> answer.statusCode("404"))))
                .rules().getFirst().ruleArn();
        RuleCondition condition = new RuleCondition();
        condition.setField("path-pattern");
        condition.setPathPatternValues(List.of(path));
        Action action = new Action();
        action.setType("authenticate-oidc");
        action.setOrder(1);
        Rule stored = new Rule();
        stored.setConditions(List.of(condition));
        stored.setActions(List.of(action));
        RequestScopes.runAs("000000000000", "us-east-1", () -> targets.restoreRuleSettings("us-east-1", rule, stored));
    }

    /** Gives the listener a first rule that forwards {@code path}, rewritten when {@code rewrite} names how. */
    private void forward(String path, String... rewrite) {
        List<RuleTransform> transforms = rewrite.length == 0 ? List.of() : List.of(RuleTransform.builder()
                .type("url-rewrite").urlRewriteConfig(url -> url.rewrites(
                        RewriteConfig.builder().regex(rewrite[0]).replace(rewrite[1]).build())).build());
        elb.createRule(request -> request.listenerArn(listener).priority(1).transforms(transforms)
                .conditions(condition -> condition.field("path-pattern").values(path))
                .actions(action -> action.type("forward").targetGroupArn(targetGroup)));
    }

    /** A request to the listener from {@code address}, which says that it forwards another's. */
    private RequestSpecification from(String address) throws UnknownHostException {
        return given().config(RestAssuredConfig.config().httpClient(HttpClientConfig.httpClientConfig()
                        .setParam("http.route.local-address", InetAddress.getByName(address))))
                .baseUri("http://127.0.0.1").port(listenerPort).header("X-Forwarded-For", FORWARDED_FOR);
    }

    /** The status of the listener's answer to a request for {@code target} as it stands. */
    private int asSent(String target) throws IOException {
        return RawHttpResponse.get(listenerPort, target).status();
    }

    /** The listener itself refuses {@code target}: what Floci answers has another body. */
    private void assertRefused(String target) throws IOException {
        RawHttpResponse response = RawHttpResponse.get(listenerPort, target);
        assertEquals("400 Bad request", response.status() + " " + response.body(), target);
    }

    /** The status with which the listener refuses a WebSocket handshake for {@code target} as it stands. */
    private int refusedHandshake(String target) throws Exception {
        WebSocketClient client = vertx.createWebSocketClient();
        try {
            WebSocketConnectOptions handshake = new WebSocketConnectOptions().setHost("127.0.0.1")
                    .setPort(listenerPort).setURI(target);
            ExecutionException refused = assertThrows(ExecutionException.class,
                    () -> await(client.connect(handshake)), target);
            return assertInstanceOf(UpgradeRejectedException.class, refused.getCause()).getStatus();
        } finally {
            await(client.close());
        }
    }

    private int overHttp2(String path) throws Exception {
        HttpClient client = vertx.createHttpClient(new HttpClientOptions().setSsl(true).setTrustAll(true)
                .setVerifyHost(false).setUseAlpn(true).setProtocolVersion(HttpVersion.HTTP_2));
        try {
            return await(client.request(new RequestOptions().setURI(path).setHost(host).setPort(listenerPort)
                            .setServer(SocketAddress.inetSocketAddress(listenerPort, "127.0.0.1"))
                            .putHeader("X-Forwarded-For", FORWARDED_FOR))
                    .compose(request -> request.send().compose(answer -> answer.body()
                            .map(ignored -> answer.statusCode()))));
        } finally {
            await(client.close());
        }
    }

    /** The port of an endpoint that answers every request and keeps those that are no health check. */
    private int backend() throws IOException {
        HttpServer backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/", exchange -> {
            if (!AlbFixtures.HEALTH_CHECK_PATH.equals(exchange.getRequestURI().getPath())) {
                target.set(exchange.getRequestURI().toString());
                received.add(exchange.getRequestHeaders());
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        backend.start();
        cleanup.register(() -> backend.stop(0));
        return backend.getAddress().getPort();
    }

    private Headers received() throws InterruptedException {
        Headers headers = received.poll(10, TimeUnit.SECONDS);
        assertNotNull(headers, "the endpoint received no request");
        return headers;
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}
