package io.floci.aws.services.elbv2;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.ForwardedHeaderRelay;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.apigatewayv2.HttpProxyApiFixtures;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.testing.AlbFixtures;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.PartitionCleanup;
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

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
    private ElasticLoadBalancingV2Client elb;
    private String loadBalancer;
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
        listen("HTTP1", LOOPBACK, RestAssured.port);
        WebSocketClient client = vertx.createWebSocketClient();
        try {
            await(client.connect(new WebSocketConnectOptions().setHost("127.0.0.1").setPort(listenerPort)
                    .setURI("/ws/" + api + "/prod").putHeader("X-Forwarded-For", FORWARDED_FOR)));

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

    /** The path of an HTTP API of this Floci, whose backend keeps the headers for {@link #received}. */
    private String api() throws IOException {
        String api = HttpProxyApiFixtures.createProxyApi(name, "", "prod", backend(), "/orders");
        cleanup.register(() -> given().when().delete("/v2/apis/" + api).then().statusCode(204));
        return "/execute-api/" + api + "/prod/orders";
    }

    /**
     * A listener with one target. AWS takes an HTTP/2 target behind HTTPS alone. The service gets the target as from a
     * rollback, as RegisterTargets takes no wildcard address.
     */
    private void listen(String targetVersion, String address, int port) throws Exception {
        String group = elb.createTargetGroup(request -> request.name(name).protocol("HTTP")
                .protocolVersion(targetVersion).port(port).targetType("ip").vpcId("vpc-local")
                .healthCheckPath(AlbFixtures.HEALTH_CHECK_PATH)).targetGroups().getFirst().targetGroupArn();
        cleanup.register(() -> AlbFixtures.deleteTargetGroup(group));
        TargetDescription target = new TargetDescription();
        target.setId(address);
        target.setPort(port);
        targets.registerTargets("us-east-1", group, List.of(target));
        CreateListenerRequest.Builder listener = CreateListenerRequest.builder().loadBalancerArn(loadBalancer)
                .port(listenerPort).protocol("HTTP")
                .defaultActions(action -> action.type("forward").targetGroupArn(group));
        if ("HTTP2".equals(targetVersion)) {
            CertificateGenerator.GeneratedCertificate pair = new CertificateGenerator()
                    .generateSelfSignedCertificate(host, List.of(), KeyAlgorithm.RSA_2048);
            String certificate = acm.importCertificate(pair.certificatePem(), pair.privateKeyPem(), null, null,
                    Map.of(), "us-east-1").getArn();
            cleanup.register(() -> acm.deleteCertificate(certificate, "us-east-1"));
            listener.protocol("HTTPS").certificates(used -> used.certificateArn(certificate));
        }
        String arn = elb.createListener(listener.build()).listeners().getFirst().listenerArn();
        cleanup.register(() -> AlbFixtures.deleteListener(arn));
        AlbFixtures.awaitListenerSocket(listenerPort);
    }

    /** A request to the listener from {@code address}, which says that it forwards another's. */
    private RequestSpecification from(String address) throws UnknownHostException {
        return given().config(RestAssuredConfig.config().httpClient(HttpClientConfig.httpClientConfig()
                        .setParam("http.route.local-address", InetAddress.getByName(address))))
                .baseUri("http://127.0.0.1").port(listenerPort).header("X-Forwarded-For", FORWARDED_FOR);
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
