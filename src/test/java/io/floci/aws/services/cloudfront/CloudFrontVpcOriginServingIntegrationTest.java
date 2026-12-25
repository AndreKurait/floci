package io.floci.aws.services.cloudfront;

import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.elbv2.ElbV2VpcOriginRelay;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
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
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.Distribution;
import software.amazon.awssdk.services.cloudfront.model.Origin;
import software.amazon.awssdk.services.cloudfront.model.OriginCustomHeader;
import software.amazon.awssdk.services.cloudfront.model.OriginProtocolPolicy;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Action;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ActionTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Certificate;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ProtocolEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetTypeEnum;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static io.floci.aws.testing.AlbFixtures.HEALTH_CHECK_PATH;
import static io.floci.aws.testing.AlbFixtures.exchange;
import static io.floci.aws.testing.AlbFixtures.withHealthCheck;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Serves distributions from internal load balancers, on the profile that runs the real ELBv2 data plane. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFrontVpcOriginServingIntegrationTest {

    private static final String ACCOUNT = "555566668141";
    private static final String CACHING_DISABLED = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad";
    private static final String ALL_VIEWER = "216adef6-5c7f-47e4-b989-5492eafa07d3";
    /** The first address of the ranges CloudFront reaches origins from. */
    private static final String CLOUDFRONT = "3.29.57.0";

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    Vertx vertx;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final AtomicReference<MultiMap> seen = new AtomicReference<>();
    private HttpServer backend;
    private VpcOriginFixture vpc;

    @BeforeEach
    void startBackend() throws Exception {
        backend = vertx.createHttpServer()
                .requestHandler(withHealthCheck(request -> {
                    seen.set(MultiMap.caseInsensitiveMultiMap().addAll(request.headers()));
                    if ("websocket".equalsIgnoreCase(request.getHeader("Upgrade"))) {
                        request.toWebSocket().onSuccess(socket -> socket.textMessageHandler(
                                text -> socket.writeTextMessage("echo:" + text)));
                        return;
                    }
                    request.body().onSuccess(body -> request.response()
                            .end(request.method() + " " + request.uri() + " " + body));
                }))
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        vpc = new VpcOriginFixture(ACCOUNT, endpoint, cleanup).withInternetGateway();
    }

    @AfterEach
    void stopBackend() throws Exception {
        backend.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
    }

    @Test
    void aRequestReachesTheListenerOfAnInternalLoadBalancer() throws Exception {
        LoadBalancer balancer = vpc.loadBalancer("vpco-serving");
        int port = listen(balancer, ProtocolEnum.HTTP, ProtocolEnum.HTTP, null);
        String domain = distribution(vpcOrigin(balancer, port, 443, "http-only"), balancer.dnsName(), null);

        assertEquals("GET /orders/a%20b ", ask(domain).header(ElbV2VpcOriginRelay.HEADER, "forged")
                .urlEncodingEnabled(false).get("/orders/a%20b").then().statusCode(200).extract().asString());
        assertEquals(balancer.dnsName() + ":" + port, seen.get().get("Host"));
        assertEquals("http", seen.get().get("X-Forwarded-Proto"));
        assertEquals(String.valueOf(port), seen.get().get("X-Forwarded-Port"));
        assertTrue(seen.get().get("X-Forwarded-For").endsWith(CLOUDFRONT), seen.get().get("X-Forwarded-For"));
        assertEquals("secret", seen.get().get("X-Origin-Verify"));
        assertFalse(seen.get().contains(ElbV2VpcOriginRelay.HEADER));

        assertEquals("POST /orders body", ask(domain).body("body").post("/orders").then().statusCode(200)
                .extract().asString());
    }

    @Test
    void theViewersHostReachesTheSameListener() throws Exception {
        LoadBalancer balancer = vpc.loadBalancer("vpco-viewer-host");
        int port = listen(balancer, ProtocolEnum.HTTP, ProtocolEnum.HTTP, null);
        String domain = distribution(vpcOrigin(balancer, port, 443, "match-viewer"), balancer.dnsName(), ALL_VIEWER);

        ask(domain).get("/").then().statusCode(200);
        assertTrue(seen.get().get("Host").startsWith(domain), seen.get().get("Host"));
        assertFalse(seen.get().contains(ElbV2VpcOriginRelay.HEADER));
    }

    @Test
    void onlyCloudFrontChoosesAListenerByItsMark() throws Exception {
        LoadBalancer balancer = vpc.loadBalancer("vpco-forged");
        listen(balancer, ProtocolEnum.HTTP, ProtocolEnum.HTTP, null);
        String listener;
        try (ElasticLoadBalancingV2Client balancers = vpc.loadBalancers()) {
            listener = balancers.describeListeners(request -> request.loadBalancerArn(balancer.loadBalancerArn()))
                    .listeners().getFirst().listenerArn();
        }
        for (String mark : List.of(listener, "0 " + listener, new ElbV2VpcOriginRelay().mark(listener, CLOUDFRONT))) {
            given().baseUri(endpoint.toString()).header(ElbV2VpcOriginRelay.HEADER, mark).get("/forged");
        }
        assertNull(seen.get());
    }

    @Test
    void anHttpsListenerNeedsACertificateForTheOrigin() throws Exception {
        LoadBalancer balancer = vpc.loadBalancer("vpco-tls");
        int port = listen(balancer, ProtocolEnum.HTTPS, ProtocolEnum.HTTP, certificate("orders.vpco.example"));
        String vpcOrigin = vpcOrigin(balancer, 80, port, "https-only");

        ask(distribution(vpcOrigin, "orders.vpco.example", null)).get("/").then().statusCode(200);
        assertEquals("https", seen.get().get("X-Forwarded-Proto"));
        assertEquals(String.valueOf(port), seen.get().get("X-Forwarded-Port"));
        ask(distribution(vpcOrigin, "other.vpco.example", null)).get("/").then().statusCode(502);
    }

    @Test
    void anOriginWithoutAListenerOfItsProtocolIsABadGateway() throws Exception {
        LoadBalancer balancer = vpc.loadBalancer("vpco-none");
        int port = listen(balancer, ProtocolEnum.HTTP, ProtocolEnum.HTTP, null);
        ask(distribution(vpcOrigin(balancer, FreePorts.anyInterfacePort(), port, "http-only"), balancer.dnsName(),
                null)).get("/").then().statusCode(502);
        ask(distribution(vpcOrigin(balancer, port, port, "https-only"), balancer.dnsName(), null))
                .get("/").then().statusCode(502);
        assertNull(seen.get());
    }

    @Test
    void aTcpListenerOfANetworkLoadBalancerIsServed() throws Exception {
        LoadBalancer balancer = vpc.loadBalancer("vpco-network", LoadBalancerTypeEnum.NETWORK, vpc.securityGroupId);
        int port = listen(balancer, ProtocolEnum.TCP, ProtocolEnum.TCP, null);
        String domain = distribution(vpcOrigin(balancer, port, 443, "http-only"), "orders.vpco.example", null);

        assertEquals("GET /orders ", ask(domain).get("/orders").then().statusCode(200).extract().asString());
        assertTrue(seen.get().get("Host").startsWith("orders.vpco.example"), seen.get().get("Host"));
        assertFalse(seen.get().contains(ElbV2VpcOriginRelay.HEADER));
    }

    @Test
    void aWebSocketIsTunneledToTheListener() throws Exception {
        LoadBalancer balancer = vpc.loadBalancer("vpco-socket");
        int port = listen(balancer, ProtocolEnum.HTTP, ProtocolEnum.HTTP, null);
        String domain = distribution(vpcOrigin(balancer, port, 443, "http-only"), balancer.dnsName(), ALL_VIEWER);
        WebSocketClient client = vertx.createWebSocketClient();
        try {
            WebSocket socket = client.connect(new WebSocketConnectOptions().setHost("127.0.0.1")
                            .setPort(endpoint.getPort()).setURI("/live").putHeader("Host", domain))
                    .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals("echo:hello", exchange(socket, "hello"));
            socket.close();
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    private RequestSpecification ask(String domain) {
        return given().baseUri(endpoint.toString()).header("Host", domain);
    }

    private String certificate(String domainName) {
        CertificateGenerator.GeneratedCertificate pair = new CertificateGenerator().generateSelfSignedCertificate(
                domainName, List.of(), KeyAlgorithm.RSA_2048);
        String arn;
        try (AcmClient acm = acm()) {
            arn = acm.importCertificate(request -> request
                    .certificate(SdkBytes.fromUtf8String(pair.certificatePem()))
                    .privateKey(SdkBytes.fromUtf8String(pair.privateKeyPem()))).certificateArn();
        }
        cleanup.register(() -> {
            try (AcmClient acm = acm()) {
                acm.deleteCertificate(request -> request.certificateArn(arn));
            }
        });
        return arn;
    }

    /** A listener on a free port that forwards to the backend, once it answers there. */
    private int listen(LoadBalancer balancer, ProtocolEnum protocol, ProtocolEnum targets, String certificate)
            throws Exception {
        int port = FreePorts.anyInterfacePort();
        try (ElasticLoadBalancingV2Client balancers = vpc.loadBalancers()) {
            String group = balancers.createTargetGroup(request -> request.name(balancer.loadBalancerName())
                    .protocol(targets).port(backend.actualPort()).vpcId(vpc.vpcId).targetType(TargetTypeEnum.IP)
                    .healthCheckProtocol(ProtocolEnum.HTTP).healthCheckPath(HEALTH_CHECK_PATH))
                    .targetGroups().getFirst().targetGroupArn();
            cleanup.register(() -> withBalancers(each -> each.deleteTargetGroup(request -> request
                    .targetGroupArn(group))));
            balancers.registerTargets(request -> request.targetGroupArn(group)
                    .targets(target -> target.id("127.0.0.1").port(backend.actualPort())));
            String listener = balancers.createListener(request -> {
                request.loadBalancerArn(balancer.loadBalancerArn()).protocol(protocol).port(port)
                        .defaultActions(Action.builder().type(ActionTypeEnum.FORWARD).targetGroupArn(group).build());
                if (certificate != null) {
                    request.certificates(Certificate.builder().certificateArn(certificate).build());
                }
            }).listeners().getFirst().listenerArn();
            cleanup.register(() -> withBalancers(each -> each.deleteListener(request -> request
                    .listenerArn(listener))));
        }
        return port;
    }

    private void withBalancers(Consumer<ElasticLoadBalancingV2Client> action) {
        try (ElasticLoadBalancingV2Client balancers = vpc.loadBalancers()) {
            action.accept(balancers);
        }
    }

    private String vpcOrigin(LoadBalancer balancer, int httpPort, int httpsPort, String policy) {
        try (CloudFrontClient client = cloudFront()) {
            String id = client.createVpcOrigin(request -> request.vpcOriginEndpointConfig(
                    VpcOriginFixture.endpointConfig("serving-" + System.nanoTime(), balancer.loadBalancerArn())
                            .toBuilder().httpPort(httpPort).httpsPort(httpsPort)
                            .originProtocolPolicy(OriginProtocolPolicy.fromValue(policy)).build())).vpcOrigin().id();
            cleanup.register(() -> {
                try (CloudFrontClient each = cloudFront()) {
                    String etag = each.getVpcOrigin(request -> request.id(id)).eTag();
                    each.deleteVpcOrigin(request -> request.id(id).ifMatch(etag));
                }
            });
            return id;
        }
    }

    /** The domain name of a distribution with the VPC origin, once it is served. */
    private String distribution(String vpcOriginId, String domainName, String originRequestPolicy) {
        try (CloudFrontClient client = cloudFront()) {
            Distribution created = client.createDistribution(request -> request.distributionConfig(config -> config
                    .callerReference("serving-" + System.nanoTime()).comment("").enabled(true)
                    .origins(origins -> origins.quantity(1).items(Origin.builder().id("balancer")
                            .domainName(domainName).vpcOriginConfig(vpc -> vpc.vpcOriginId(vpcOriginId))
                            .customHeaders(headers -> headers.quantity(2).items(
                                    OriginCustomHeader.builder().headerName("X-Origin-Verify")
                                            .headerValue("secret").build(),
                                    OriginCustomHeader.builder().headerName(ElbV2VpcOriginRelay.HEADER.toLowerCase(Locale.ROOT))
                                            .headerValue("own").build()))
                            .build()))
                    .defaultCacheBehavior(behavior -> behavior.targetOriginId("balancer")
                            .viewerProtocolPolicy("allow-all").cachePolicyId(CACHING_DISABLED)
                            .originRequestPolicyId(originRequestPolicy)
                            .allowedMethods(methods -> methods.quantity(7).itemsWithStrings("GET", "HEAD", "OPTIONS",
                                    "PUT", "PATCH", "POST", "DELETE"))))).distribution();
            cleanup.register(() -> delete(created.id()));
            return created.domainName();
        }
    }

    private void delete(String distribution) {
        try (CloudFrontClient client = cloudFront()) {
            String etag = client.updateDistribution(request -> request.id(distribution)
                    .ifMatch(client.getDistribution(read -> read.id(distribution)).eTag())
                    .distributionConfig(client.getDistributionConfig(read -> read.id(distribution))
                            .distributionConfig().toBuilder().enabled(false).build())).eTag();
            client.deleteDistribution(request -> request.id(distribution).ifMatch(etag));
        }
    }

    private CloudFrontClient cloudFront() {
        return AwsTestClients.create(CloudFrontClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
    }

    private AcmClient acm() {
        return AwsTestClients.create(AcmClient.builder(), ACCOUNT, VpcOriginFixture.REGION, endpoint);
    }
}
