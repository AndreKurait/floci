package io.floci.aws.services.cloudfront;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.services.cloudfront.model.CacheBehavior;
import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.KeyGroup;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.cloudfront.model.PublicKey;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.WebsiteConfiguration;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RawHttpResponse;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.ALL_VIEWER_EXCEPT_HOST_HEADER;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.CACHING_DISABLED;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every origin Floci answers for itself is asked only for the page whose path chose the cache behavior, whatever the
 * spelling of the viewer's path. Behind {@code /private/*} and {@code /docs/*} a viewer needs a signature.
 */
@QuarkusTest
class CloudFrontOriginPathReadingTest {

    private static final String REFUSED = "400";
    private static final String UNSIGNED = "403";
    private static final Map<String, String> PAGES = Map.of("page.html", "TOP", "private/page.html", "PRIVATE",
            "folder/page.html", "FOLDER", "docs/user1/page.html", "USER1", "docs/user2/page.html", "USER2",
            "semi;colon/a;b.html", "NAMED");
    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private enum Served { WEBSITE, OWN_ADDRESS, PRESIGNED_S3, HTTP_API, WEB_FUNCTION }

    @Inject
    CloudFrontService cloudFrontService;

    @Inject
    S3Service s3Service;

    @Inject
    IamService iamService;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String suffix = Long.toString(System.nanoTime(), 36);
    private HttpServer backend;
    private KeyPair keys;
    private String keyPairId;

    @AfterEach
    void stopBackend() {
        if (backend != null) {
            backend.stop(0);
        }
    }

    @ParameterizedTest
    @EnumSource
    void aPathThatCanBeReadAsAnotherPageIsRefused(Served served) throws Exception {
        Distribution distribution = distribution(served);

        Map<String, String> expected = new LinkedHashMap<>();
        for (String path : List.of("/pub%2Fx/../private/page.html", "/pub%2fx/../private/page.html",
                "/private/%2e%2e/../page.html", "/private/%2E%2E/../page.html", "/private/.%2e/../page.html",
                "/folder/%2e%2e/page.html", "/folder/%2e/page.html", "/private%2F..%2Fpage.html")) {
            expected.put(path, REFUSED);
        }
        assertEquals(expected, answers(served, distribution, expected));
    }

    /** Presigned S3 and a Web Function get the viewer's dot segments, the other origins the page the path names. */
    @ParameterizedTest
    @EnumSource
    void anEncodedDotBehindAnEncodedSlashNamesNoOtherPage(Served served) throws Exception {
        Distribution distribution = distribution(served);
        String answer = served == Served.PRESIGNED_S3 || served == Served.WEB_FUNCTION ? REFUSED : "404";

        Map<String, String> expected = new LinkedHashMap<>();
        for (String path : List.of("/pub/x%2Fy/../%2e/../private/page.html",
                "/pub/x%2fy/../%2E/../private/page.html")) {
            expected.put(path, answer);
        }
        assertEquals(expected, answers(served, distribution, expected));
    }

    @ParameterizedTest
    @EnumSource
    void aRestrictedPageNeedsItsSignatureUnderEveryPathThatNamesIt(Served served) throws Exception {
        Distribution distribution = distribution(served);

        Map<String, String> expected = new LinkedHashMap<>();
        for (String path : List.of("/private/page.html", "//private//page.html", "/private%2Fpage.html",
                "/pub/../private/page.html", "/../private/page.html", "/pub//../private/page.html",
                "/%70rivate/page.html", "/pub/%2e%2e/private/page.html", "/pub%2F..%2Fprivate/page.html",
                "/private/page%2Ehtml", "/private/;x/page.html", "/pub%2F../private%2Fx/../page.html",
                "/private/%0A/page.html", "/private/%E2%80%A8page.html")) {
            expected.put(path, UNSIGNED);
        }
        assertEquals(expected, answers(served, distribution, expected));
    }

    @ParameterizedTest
    @EnumSource
    void whatIsNoDotSegmentOrSlashToCloudFrontIsNoneToTheOrigin(Served served) throws Exception {
        Distribution distribution = distribution(served);

        Map<String, String> expected = new LinkedHashMap<>();
        for (String path : List.of("/private;x/page.html", "/private;/page.html", "/pub/..;/private/page.html",
                "/pub/%252e%252e/private/page.html", "/private%252Fpage.html", "/pub%5C..%5Cprivate/page.html",
                "/private%5Cpage.html", "/PRIVATE/page.html", "/private%3Bx/page.html")) {
            expected.put(path, served == Served.WEB_FUNCTION ? "503 ENDPOINT" : "404");
        }
        if (served == Served.HTTP_API) {
            // An API takes a dot segment with a parameter for one.
            expected.put("/pub/..;/private/page.html", REFUSED);
        }
        assertEquals(expected, answers(served, distribution, expected));
    }

    @ParameterizedTest
    @EnumSource
    void aPathWithOneReadingIsServed(Served served) throws Exception {
        Distribution distribution = distribution(served);

        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("/", "200 TOP");
        expected.put("/page.html", "200 TOP");
        expected.put("/%70age%2Ehtml", "200 TOP");
        expected.put("/folder/page.html", "200 FOLDER");
        expected.put("/folder%2Fpage.html", "200 FOLDER");
        expected.put("/folder%2fpage.html", "200 FOLDER");
        if (served != Served.PRESIGNED_S3) {
            // S3 takes the path of a presigned request for the key as it stands.
            expected.put("//page.html", "200 TOP");
            expected.put("/folder//page.html", "200 FOLDER");
            expected.put("/folder/../page.html", "200 TOP");
            expected.put("/folder/./page.html", "200 FOLDER");
        }
        expected.put("/semi;colon/a;b.html", "200 NAMED");
        expected.put("/semi%3Bcolon/a%3bb.html", "200 NAMED");
        if (served == Served.WEB_FUNCTION) {
            expected.replaceAll((path, answer) -> "503 ENDPOINT");
        }
        assertEquals(expected, answers(served, distribution, expected));
    }

    @ParameterizedTest
    @EnumSource
    void anErrorPageIsServedInPlaceOfARefusal(Served served) throws Exception {
        Distribution distribution = distribution(served, config -> config.setCustomErrorResponses(List.of(
                Map.of("ErrorCode", "400", "ResponseCode", "200", "ResponsePagePath", "/folder/page.html"))));

        assertEquals(served == Served.WEB_FUNCTION ? "503 ENDPOINT" : "200 FOLDER",
                answer(served, distribution, "/pub%2Fx/../private/page.html", null));
    }

    /** Floci asks for the page without the query that stands in the setting. */
    @ParameterizedTest
    @EnumSource(names = {"WEBSITE", "OWN_ADDRESS", "HTTP_API"})
    void aDefaultRootObjectOrAnErrorPageWithAQueryIsServed(Served served) throws Exception {
        Distribution distribution = distribution(served, config -> {
            config.setDefaultRootObject("folder/page.html?shown=root");
            config.setCustomErrorResponses(List.of(Map.of("ErrorCode", "404", "ResponseCode", "200",
                    "ResponsePagePath", "/page.html?from=/private/page.html")));
        });

        assertEquals("200 FOLDER", answer(served, distribution, "/", null));
        assertEquals("200 TOP", answer(served, distribution, "/nothing.html", null));
    }

    @ParameterizedTest
    @EnumSource
    void aCustomPolicyForOneFolderOpensNoOther(Served served) throws Exception {
        Distribution distribution = distribution(served);
        String policy = policy("http://" + distribution.getDomainName() + "/docs/user1/*");

        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("/docs/user1/page.html", "200 USER1");
        expected.put("/docs/user2/page.html", UNSIGNED);
        expected.put("/docs/user1/../user2/page.html", UNSIGNED);
        expected.put("/docs/user1/x/../../user2/page.html", UNSIGNED);
        expected.put("/docs/user1/%2e%2e/user2/page.html", REFUSED);
        expected.put("/docs/user1%2F..%2Fuser2/page.html", UNSIGNED);
        expected.put("/docs/user1/..%2Fuser2/page.html", REFUSED);
        if (served != Served.PRESIGNED_S3) {
            expected.put("/docs/user1/./page.html", "200 USER1");
            expected.put("/docs/user1//page.html", "200 USER1");
            expected.put("/docs/user1/x/../page.html", "200 USER1");
        }
        if (served == Served.WEB_FUNCTION) {
            expected.replaceAll((path, answer) -> answer.startsWith("200") ? "503 ENDPOINT" : answer);
        }
        Map<String, String> answers = new LinkedHashMap<>();
        for (String path : expected.keySet()) {
            answers.put(path, answer(served, distribution, path, "Policy=" + cfBase64(policy) + "&" + signed(policy)));
        }
        assertEquals(expected, answers);
    }

    /** What is signed is the page with the path as it stands, so its dot segments are the signer's own. */
    @ParameterizedTest
    @EnumSource(names = {"WEBSITE", "OWN_ADDRESS", "HTTP_API"})
    void aSignatureForTheVeryUrlHoldsWithItsDotSegments(Served served) throws Exception {
        Distribution distribution = distribution(served);
        String path = "/docs/user1/../user2/page.html";
        String url = "http://" + distribution.getDomainName() + path;
        long expires = Instant.now().getEpochSecond() + 3600;
        String canned = "{\"Statement\":[{\"Resource\":\"" + url + "\",\"Condition\":{\"DateLessThan\":"
                + "{\"AWS:EpochTime\":" + expires + "}}}]}";
        String custom = policy(url);

        assertEquals("200 USER2", answer(served, distribution, path, "Expires=" + expires + "&" + signed(canned)));
        assertEquals("200 USER2",
                answer(served, distribution, path, "Policy=" + cfBase64(custom) + "&" + signed(custom)));
    }

    private Map<String, String> answers(Served served, Distribution distribution, Map<String, String> expected)
            throws IOException {
        Map<String, String> answers = new LinkedHashMap<>();
        for (String path : expected.keySet()) {
            answers.put(path, answer(served, distribution, path, null));
        }
        return answers;
    }

    /** The status of the answer, with the page it has; the client sends the path as it stands. */
    private String answer(Served served, Distribution distribution, String path, String query) throws IOException {
        String parameters = served != Served.PRESIGNED_S3 ? query : query == null ? presign() : presign() + "&" + query;
        RawHttpResponse response = RawHttpResponse.exchange(RestAssured.port, "GET " + path
                + (parameters == null ? "" : "?" + parameters) + " HTTP/1.1\r\nHost: " + distribution.getDomainName()
                + "\r\nConnection: close\r\n\r\n");
        if (response.header("lambda-web-error-type") != null) {
            return response.status() + " ENDPOINT";
        }
        return response.status() == 200 ? "200 " + response.body() : String.valueOf(response.status());
    }

    /** A presigned read, which goes to S3 as it came: S3 takes any signature while it does not verify them. */
    private static String presign() {
        String date = AMZ_DATE.format(Instant.now());
        return "X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Credential=AKIDEXAMPLE%2F" + date.substring(0, 8)
                + "%2Fus-east-1%2Fs3%2Faws4_request&X-Amz-Date=" + date
                + "&X-Amz-Expires=3600&X-Amz-SignedHeaders=host&X-Amz-Signature=00";
    }

    private Distribution distribution(Served served) throws Exception {
        return distribution(served, config -> { });
    }

    private Distribution distribution(Served served, Consumer<DistributionConfig> change)
            throws Exception {
        Origin origin = origin(served);
        String keyGroup = keyGroup();
        DistributionConfig config = new DistributionConfig();
        config.setEnabled(true);
        config.setDefaultRootObject("page.html");
        config.setOrigins(List.of(origin));
        DefaultCacheBehavior open = new DefaultCacheBehavior();
        open.setTargetOriginId(origin.getId());
        open.setViewerProtocolPolicy("allow-all");
        open.setAllowedMethods(List.of("GET", "HEAD"));
        open.setCachePolicyId(CACHING_DISABLED);
        open.setOriginRequestPolicyId(ALL_VIEWER_EXCEPT_HOST_HEADER);
        config.setDefaultCacheBehavior(open);
        config.setCacheBehaviors(List.of(restricted("/private/*", origin, keyGroup),
                restricted("/docs/*", origin, keyGroup)));
        change.accept(config);
        Distribution distribution = new Distribution();
        distribution.setConfig(config);
        Distribution created = cloudFrontService.createDistribution(distribution, Map.of());
        cleanup.register(() -> cloudFrontService.removeDistribution(created.getId()));
        return created;
    }

    private static CacheBehavior restricted(String pattern, Origin origin, String keyGroup) {
        CacheBehavior behavior = new CacheBehavior();
        behavior.setPathPattern(pattern);
        behavior.setTargetOriginId(origin.getId());
        behavior.setViewerProtocolPolicy("allow-all");
        behavior.setAllowedMethods(List.of("GET", "HEAD"));
        behavior.setCachePolicyId(CACHING_DISABLED);
        behavior.setOriginRequestPolicyId(ALL_VIEWER_EXCEPT_HOST_HEADER);
        behavior.setTrustedKeyGroups(List.of(keyGroup));
        return behavior;
    }

    private Origin origin(Served served) throws IOException {
        return switch (served) {
            case WEBSITE -> CustomOriginDistributions.origin(
                    bucket() + ".s3-website-us-east-1.amazonaws.com", "", 80, 443, "http-only");
            case OWN_ADDRESS -> CustomOriginDistributions.origin(
                    "localhost", "/" + bucket(), RestAssured.port, 443, "http-only");
            case PRESIGNED_S3 -> {
                Origin origin = new Origin();
                origin.setId("s3");
                origin.setDomainName(bucket() + ".s3.us-east-1.amazonaws.com");
                origin.setS3OriginConfig(new LinkedHashMap<>(Map.of("OriginAccessIdentity", "")));
                yield origin;
            }
            case HTTP_API -> CustomOriginDistributions.origin(
                    httpApi() + ".execute-api.us-east-1.amazonaws.com", "/prod", 80, 443, "https-only");
            case WEB_FUNCTION -> {
                String endpoint = disabledWebFunction();
                yield CustomOriginDistributions.origin(
                        endpoint.substring(0, endpoint.lastIndexOf(':')), "", 80, 443, "https-only");
            }
        };
    }

    private String bucket() {
        String bucket = "cf-reading-" + suffix;
        s3Service.createBucket(bucket, "us-east-1");
        cleanup.register(() -> s3Service.deleteBucket(bucket));
        PAGES.forEach((key, text) -> {
            s3Service.putObject(bucket, key, text.getBytes(StandardCharsets.UTF_8), "text/html", Map.of());
            cleanup.register(() -> s3Service.deleteObject(bucket, key));
        });
        s3Service.putBucketWebsite(bucket, new WebsiteConfiguration("page.html", null));
        return bucket;
    }

    /** An HTTP API with a route to each page, whose integration answers with the page's text. */
    private String httpApi() throws IOException {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/", exchange -> {
            byte[] text = exchange.getRequestURI().getPath().substring(1).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, text.length);
            exchange.getResponseBody().write(text);
            exchange.close();
        });
        backend.start();
        String apis = "/v2/apis";
        String apiId = given().contentType(ContentType.JSON).body(Map.of("name", "reading", "protocolType", "HTTP"))
                .when().post(apis).then().statusCode(201).extract().path("apiId");
        cleanup.register(() -> given().when().delete(apis + "/" + apiId));
        given().contentType(ContentType.JSON).body(Map.of("stageName", "prod", "autoDeploy", true))
                .when().post(apis + "/" + apiId + "/stages").then().statusCode(201);
        PAGES.forEach((page, text) -> {
            String integration = given().contentType(ContentType.JSON)
                    .body(Map.of("integrationType", "HTTP_PROXY", "integrationMethod", "GET", "integrationUri",
                            "http://127.0.0.1:" + backend.getAddress().getPort() + "/" + text,
                            "payloadFormatVersion", "1.0"))
                    .when().post(apis + "/" + apiId + "/integrations")
                    .then().statusCode(201).extract().path("integrationId");
            given().contentType(ContentType.JSON)
                    .body(Map.of("routeKey", "GET /" + page, "target", "integrations/" + integration))
                    .when().post(apis + "/" + apiId + "/routes").then().statusCode(201);
        });
        return apiId;
    }

    /** The endpoint of a Web Function whose answer, without a container, is that it is disabled. */
    private String disabledWebFunction() {
        String name = "cf-reading-" + suffix;
        String domain = CloudFrontWebFunctionOriginServingTest.createFunction(
                s3Service, iamService, cleanup, name, "ApplicationManaged");
        given().contentType(ContentType.JSON).body("{\"throttleConfig\": {\"rateLimit\": 0}}")
                .when().patch("/2025-03-07/web-functions/" + name + "/endpoints/dev").then().statusCode(202);
        return domain;
    }

    private String keyGroup() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keys = generator.generateKeyPair();
        PublicKey key = new PublicKey();
        key.setName("pk-" + suffix);
        key.setCallerReference("cr-" + suffix);
        key.setEncodedKey("-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder()
                .encodeToString(keys.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----");
        PublicKey created = cloudFrontService.createPublicKey(key);
        keyPairId = created.getId();
        cleanup.register(() -> cloudFrontService.deletePublicKey(created.getId(), created.getEtag()));
        KeyGroup group = new KeyGroup();
        group.setName("kg-" + suffix);
        group.setItems(List.of(keyPairId));
        KeyGroup createdGroup = cloudFrontService.createKeyGroup(group);
        cleanup.register(() -> cloudFrontService.deleteKeyGroup(createdGroup.getId(), createdGroup.getEtag()));
        return createdGroup.getId();
    }

    private static String policy(String resource) {
        return "{\"Statement\":[{\"Resource\":\"" + resource + "\",\"Condition\":{\"DateLessThan\":"
                + "{\"AWS:EpochTime\":" + (Instant.now().getEpochSecond() + 3600) + "}}}]}";
    }

    private String signed(String policy) throws Exception {
        Signature signer = Signature.getInstance("SHA1withRSA");
        signer.initSign(keys.getPrivate());
        signer.update(policy.getBytes(StandardCharsets.UTF_8));
        return "Signature=" + cfBase64(signer.sign()) + "&Key-Pair-Id=" + keyPairId;
    }

    private static String cfBase64(String text) {
        return cfBase64(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String cfBase64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes).replace('+', '-').replace('=', '_').replace('/', '~');
    }
}
