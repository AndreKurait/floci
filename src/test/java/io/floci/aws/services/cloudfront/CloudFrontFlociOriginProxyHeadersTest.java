package io.floci.aws.services.cloudfront;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.services.apigatewayv2.HttpProxyApiFixtures;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3EnforceAuthProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.HttpClientConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.specification.RequestSpecification;
import io.vertx.core.Vertx;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.awscore.presigner.PresignedRequest;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.IntegrationType;
import software.amazon.awssdk.services.apigatewayv2.model.ProtocolType;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.ALL_VIEWER_EXCEPT_HOST_HEADER;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.CONTENT_TYPE;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.pathAndQuery;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.presign;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.toDistribution;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.uploadDistribution;
import static io.floci.aws.services.cloudfront.CloudFrontS3AuthServingTest.conditionalReadPolicy;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An origin that Floci serves sees the request CloudFront makes, also where Floci trusts a reverse proxy on its own
 * host: not what the viewer's request says of one. The headers themselves still reach an API's backend.
 */
@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CloudFrontFlociOriginProxyHeadersTest {

    private static final String FORWARDED_FOR = "192.0.2.7";
    private static final String OTHER_NAME = "[::ffff:127.0.0.1]";

    @Inject
    CloudFrontService cloudFrontService;

    @Inject
    S3Service s3Service;

    @Inject
    Vertx vertx;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final BlockingQueue<Headers> received = new LinkedBlockingQueue<>();
    private String bucket;
    private Distribution website;

    @BeforeEach
    void createWebsite() {
        bucket = "cf-proxied-" + Long.toString(System.nanoTime(), 36);
        website = new CustomOriginDistributions(cloudFrontService, cleanup).website(s3Service, bucket);
        s3Service.deletePublicAccessBlock(bucket);
    }

    /** The third origin is an address CloudFront doesn't know for Floci's own, so it asks it as any other one. */
    @ParameterizedTest
    @CsvSource({"X-Forwarded-For, 192.0.2.7, IpAddress, aws:SourceIp, 192.0.2.7/32",
            "X-Forwarded-Ssl, on, Bool, aws:SecureTransport, true"})
    void aViewersWordOfAProxyOpensNothing(String header, String value, String operator, String key, String wanted) {
        s3Service.putBucketPolicy(bucket, conditionalReadPolicy(bucket, operator, key, wanted));

        given().header("Host", bucket + ".s3-website-us-east-1.amazonaws.com").header(header, value)
                .when().get("/").then().statusCode(200);
        given().header("Host", website.getDomainName()).header(header, value)
                .when().get("/").then().statusCode(403);

        given().header(header, value).when().get("/" + bucket + "/index.html").then().statusCode(200);
        given().header("Host", flociOrigin("/" + bucket).getDomainName()).header(header, value)
                .when().get("/index.html").then().statusCode(403);
        given().header("Host", flociOrigin(OTHER_NAME, "/" + bucket).getDomainName()).header(header, value)
                .when().get("/index.html").then().statusCode(403);
    }

    @Test
    void theSourceAddressIsFlocisOwn() {
        s3Service.putBucketPolicy(bucket, conditionalReadPolicy(bucket, "IpAddress", "aws:SourceIp", "127.0.0.1/32"));

        given().header("Host", website.getDomainName()).header("X-Forwarded-For", FORWARDED_FOR)
                .when().get("/").then().statusCode(200);
        given().header("Host", flociOrigin("/" + bucket).getDomainName()).header("X-Forwarded-For", FORWARDED_FOR)
                .when().get("/index.html").then().statusCode(200);
        given().header("Host", flociOrigin(OTHER_NAME, "/" + bucket).getDomainName())
                .header("X-Forwarded-For", FORWARDED_FOR).when().get("/index.html").then().statusCode(200);
    }

    @Test
    void s3JudgesAPresignedRequestByFlocisAddress() {
        String uploads = CloudFrontPresignedS3Fixtures.bucket("proxied");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, uploads);
        cleanup.register(() -> cloudFrontService.removeDistribution(distribution.getId()));
        s3Service.putObject(uploads, "a.png", new byte[] {1}, CONTENT_TYPE, Map.of());
        PresignedRequest get = presign(presigner -> presigner.presignGetObject(request -> request
                .signatureDuration(Duration.ofMinutes(15))
                .getObjectRequest(object -> object.bucket(uploads).key("a.png"))));

        s3Service.putBucketPolicy(uploads, denial(uploads, "IpAddress"));
        toDistribution(distribution, get).header("X-Forwarded-For", FORWARDED_FOR)
                .when().get(pathAndQuery(get)).then().statusCode(200);
        s3Service.putBucketPolicy(uploads, denial(uploads, "NotIpAddress"));
        toDistribution(distribution, get).header("X-Forwarded-For", FORWARDED_FOR)
                .when().get(pathAndQuery(get)).then().statusCode(403);
    }

    /** The viewer comes through the trusted proxy, whose word for its address CloudFront takes, or on its own. */
    @ParameterizedTest
    @CsvSource({"127.0.0.1, 192.0.2.7", "127.0.0.3, 127.0.0.3"})
    void anApiSeesFlocisAddressAndItsBackendTheViewers(String from, String viewer) throws Exception {
        String api = HttpProxyApiFixtures.createProxyApi("cf-proxied", "", "prod", backend(), "/orders");
        cleanup.register(() -> given().when().delete("/v2/apis/" + api).then().statusCode(204));
        Distribution distribution = new CustomOriginDistributions(cloudFrontService, cleanup).create(
                CustomOriginDistributions.origin(api + ".execute-api.us-east-1.amazonaws.com", "/prod", 80, 443,
                        "https-only"), ALL_VIEWER_EXCEPT_HOST_HEADER);

        from(from).header("Host", distribution.getDomainName()).header("X-Forwarded-For", FORWARDED_FOR)
                .when().get("/orders").then().statusCode(200);

        String forwarded = received().getFirst("Forwarded");
        assertTrue(forwarded.startsWith("for=" + FORWARDED_FOR + ",for=" + viewer + ",for=127.0.0.1;"), forwarded);
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost", OTHER_NAME, "0.0.0.0"})
    void aWebSocketApiSeesFlocisAddress(String origin) throws Exception {
        ApiGatewayV2Client apis = AwsTestClients.create(ApiGatewayV2Client.builder(), "test", Region.US_EAST_1);
        cleanup.register(apis::close);
        String uri = "http://127.0.0.1:" + backend() + "/connect";
        String api = apis.createApi(request -> request.name("cf-proxied").protocolType(ProtocolType.WEBSOCKET)
                .routeSelectionExpression("$request.body.action")).apiId();
        cleanup.register(() -> apis.deleteApi(request -> request.apiId(api)));
        String integration = apis.createIntegration(request -> request.apiId(api)
                .integrationType(IntegrationType.HTTP_PROXY).integrationMethod("POST").integrationUri(uri)
                .requestParameters(Map.of("integration.request.header.X-Source", "context.identity.sourceIp")))
                .integrationId();
        apis.createRoute(request -> request.apiId(api).routeKey("$connect").target("integrations/" + integration));
        apis.createStage(request -> request.apiId(api).stageName("prod"));
        WebSocketClient client = vertx.createWebSocketClient();
        try {
            client.connect(new WebSocketConnectOptions().setHost("127.0.0.1").setPort(RestAssured.port)
                            .setURI("/prod").putHeader("Host", flociOrigin(origin, "/ws/" + api).getDomainName())
                            .putHeader("X-Forwarded-For", FORWARDED_FOR))
                    .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);

            assertEquals("127.0.0.1", received().getFirst("X-Source"));
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    /** A distribution whose origin is Floci's own endpoint. */
    private Distribution flociOrigin(String originPath) {
        return flociOrigin("localhost", originPath);
    }

    private Distribution flociOrigin(String domainName, String originPath) {
        return new CustomOriginDistributions(cloudFrontService, cleanup).create(CustomOriginDistributions.origin(
                domainName, originPath, RestAssured.port, 443, "http-only"), ALL_VIEWER_EXCEPT_HOST_HEADER);
    }

    private static String denial(String bucket, String operator) {
        return """
                {"Version":"2012-10-17","Statement":{"Effect":"Deny","Principal":"*","Action":"s3:GetObject",
                 "Resource":"arn:aws:s3:::%s/*","Condition":{"%s":{"aws:SourceIp":"%s/32"}}}}"""
                .formatted(bucket, operator, FORWARDED_FOR);
    }

    private static RequestSpecification from(String address) throws UnknownHostException {
        return given().config(RestAssuredConfig.config().httpClient(HttpClientConfig.httpClientConfig()
                .setParam("http.route.local-address", InetAddress.getByName(address))));
    }

    /** The port of a backend that answers every request and keeps its headers for {@link #received}. */
    private int backend() throws IOException {
        HttpServer backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/", exchange -> {
            received.add(exchange.getRequestHeaders());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        backend.start();
        cleanup.register(() -> backend.stop(0));
        return backend.getAddress().getPort();
    }

    private Headers received() throws InterruptedException {
        Headers headers = received.poll(10, TimeUnit.SECONDS);
        assertNotNull(headers, "the backend received no request");
        return headers;
    }
}
