package io.floci.aws.services.elbv2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Action;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.RewriteConfig;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Rule;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.RuleCondition;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.RuleTransform;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.AlbFixtures.awaitListenerSocket;
import static io.floci.aws.testing.AlbFixtures.createListener;
import static io.floci.aws.testing.AlbFixtures.createLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.createTargetGroup;
import static io.floci.aws.testing.AlbFixtures.deleteListener;
import static io.floci.aws.testing.AlbFixtures.deleteLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.deleteTargetGroup;
import static io.floci.aws.testing.AlbFixtures.exchange;
import static io.floci.aws.testing.AlbFixtures.registerTarget;
import static io.floci.aws.testing.AlbFixtures.withHealthCheck;
import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The transforms of a listener rule, set and read with the AWS SDK and seen by a target behind a real listener. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class ElbV2RuleTransformsIntegrationTest {

    private static final RuleTransform HOST = RuleTransform.builder().type("host-header-rewrite")
            .hostHeaderRewriteConfig(config -> config.rewrites(
                    rewrite("^mywebsite-(.+).com$", "internal.dev.$1.myweb.com")))
            .build();
    private static final RuleTransform URL = url("^/dp/([A-Za-z0-9]+)/?$", "/product.php?id=$1");

    @Inject
    Vertx vertx;

    @TestHTTPResource
    URI endpoint;

    private HttpServer backend;
    private ElasticLoadBalancingV2Client elb;
    private String loadBalancerArn;
    private String targetGroupArn;
    private String listenerArn;
    private int listenerPort;

    @BeforeEach
    void startATargetThatNamesTheHostAndUriItIsAskedFor() throws Exception {
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), "000000000000", Region.US_EAST_1, endpoint);
        backend = vertx.createHttpServer().requestHandler(withHealthCheck(request -> {
            String asked = request.getHeader("Host") + " " + request.uri();
            if ("websocket".equalsIgnoreCase(request.getHeader("Upgrade"))) {
                request.toWebSocket().onSuccess(socket ->
                        socket.textMessageHandler(ignored -> socket.writeTextMessage(asked)));
            } else {
                request.response().end(asked);
            }
        })).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        listenerPort = FreePorts.anyInterfacePort();
        loadBalancerArn = createLoadBalancer("rule-transforms-lb");
        targetGroupArn = createTargetGroup("rule-transforms-tg", "ip", backend.actualPort());
        registerTarget(targetGroupArn, "127.0.0.1", backend.actualPort());
        listenerArn = createListener(loadBalancerArn, targetGroupArn, listenerPort);
        awaitListenerSocket(listenerPort);
        await().atMost(Duration.ofSeconds(5)).ignoreExceptionsInstanceOf(IOException.class)
                .until(() -> get("/ready", "a.example").startsWith("HTTP/1.1 200 "));
    }

    @AfterEach
    void removeTheLoadBalancer() throws Exception {
        deleteListener(listenerArn);
        deleteTargetGroup(targetGroupArn);
        deleteLoadBalancer(loadBalancerArn);
        elb.close();
        backend.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    // Catches: transforms of a rule were dropped, so its target got the client's own host and URL.
    @Test
    void theTargetGetsTheHostAndUrlTheRuleMade() throws Exception {
        createRule(1, "/dp/*", HOST, URL);

        assertEquals("internal.dev.example.myweb.com:" + listenerPort + " /product.php?id=B09G3HRMW",
                body(get("/dp/B09G3HRMW", "mywebsite-example.com")));
        assertEquals("internal.dev.example.myweb.com:" + listenerPort + " /dp/a/b?c=d",
                body(get("/dp/a/b?c=d", "mywebsite-example.com")));
        assertEquals("other.example:" + listenerPort + " /product.php?id=1", body(get("/dp/1", "other.example")));
        assertEquals("mywebsite-example.com:" + listenerPort + " /other",
                body(get("/other", "mywebsite-example.com")), "the default rule has no transform");
    }

    @Test
    void theRewrittenHostIsSentWhereTheClientsWouldBePreserved() throws Exception {
        createRule(1, "/dp/*", HOST);
        elb.modifyLoadBalancerAttributes(request -> request.loadBalancerArn(loadBalancerArn).attributes(attribute ->
                attribute.key("routing.http.preserve_host_header.enabled").value("true")));

        assertEquals("internal.dev.example.myweb.com /dp/1", body(get("/dp/1", "mywebsite-example.com")));
        assertEquals("other.example /dp/1", body(get("/dp/1", "other.example")));
    }

    @Test
    void aWebSocketHandshakeIsRewrittenToo() throws Exception {
        createRule(1, "/dp/*", HOST, URL);
        WebSocketClient client = vertx.createWebSocketClient();
        try {
            WebSocket socket = client.connect(new WebSocketConnectOptions().setHost("127.0.0.1").setPort(listenerPort)
                            .setURI("/dp/7").setHeaders(MultiMap.caseInsensitiveMultiMap()
                                    .set("Host", "mywebsite-example.com")))
                    .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals("internal.dev.example.myweb.com:" + listenerPort + " /product.php?id=7",
                    exchange(socket, "?"));
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void aTransformThatFailsAnswers500() throws Exception {
        createRule(1, "/bad/*", url("^/bad/", "no-path"));

        assertEquals("HTTP/1.1 500", get("/bad/x", "a.example").substring(0, 12));
    }

    @Test
    void transformsAreDescribedChangedKeptAndReset() {
        Rule created = createRule(5, "/dp/*", HOST, URL);
        assertEquals(List.of(HOST, URL), created.transforms());
        assertEquals(List.of(HOST, URL), describe(created).transforms());

        elb.modifyRule(request -> request.ruleArn(created.ruleArn())
                .conditions(RuleCondition.builder().field("path-pattern").values("/x").build()));
        elb.setRulePriorities(request -> request.rulePriorities(pair -> pair.ruleArn(created.ruleArn()).priority(6)));
        assertEquals(List.of(HOST, URL), describe(created).transforms());

        Rule modified = elb.modifyRule(request -> request.ruleArn(created.ruleArn()).transforms(URL))
                .rules().getFirst();
        assertEquals(List.of(URL), modified.transforms());
        assertEquals(List.of("/x"), modified.conditions().getFirst().values());

        assertAwsError("ValidationError", 400, () -> elb.modifyRule(request ->
                request.ruleArn(created.ruleArn()).transforms(HOST).resetTransforms(true)));
        assertEquals(List.of(URL), describe(created).transforms());

        elb.modifyRule(request -> request.ruleArn(created.ruleArn()).resetTransforms(true));
        assertEquals(List.of(), describe(created).transforms());
    }

    @Test
    void aRuleTakesOneTransformOfATypeAndTheDefaultRuleTakesNone() {
        assertAwsError("ValidationError", 400, () -> createRule(1, "/a", URL, url("^/a$", "/b")));
        assertAwsError("ValidationError", 400, () -> createRule(1, "/a", url("(?=a)", "/b")));
        assertEquals(1, elb.describeRules(request -> request.listenerArn(listenerArn)).rules().size());

        String defaultRule = elb.describeRules(request -> request.listenerArn(listenerArn))
                .rules().getFirst().ruleArn();
        assertAwsError("OperationNotPermitted", 400, () -> elb.modifyRule(request ->
                request.ruleArn(defaultRule).transforms(URL)));
    }

    private Rule createRule(int priority, String path, RuleTransform... transforms) {
        return elb.createRule(request -> request.listenerArn(listenerArn).priority(priority)
                .conditions(RuleCondition.builder().field("path-pattern").values(path).build())
                .actions(Action.builder().type("forward").targetGroupArn(targetGroupArn).build())
                .transforms(transforms)).rules().getFirst();
    }

    private Rule describe(Rule rule) {
        return elb.describeRules(request -> request.ruleArns(rule.ruleArn())).rules().getFirst();
    }

    private static RuleTransform url(String regex, String replace) {
        return RuleTransform.builder().type("url-rewrite")
                .urlRewriteConfig(config -> config.rewrites(rewrite(regex, replace))).build();
    }

    private static RewriteConfig rewrite(String regex, String replace) {
        return RewriteConfig.builder().regex(regex).replace(replace).build();
    }

    private static String body(String response) {
        return response.substring(response.indexOf("\r\n\r\n") + 4);
    }

    private String get(String target, String host) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", listenerPort)) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write(("GET " + target + " HTTP/1.1\r\nHost: " + host
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }
}
