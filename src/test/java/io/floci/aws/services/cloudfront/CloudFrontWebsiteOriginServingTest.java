package io.floci.aws.services.cloudfront;

import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.WebsiteConfiguration;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RawHttpResponse;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** Distributions whose custom origin is the website endpoint of a bucket in this Floci, answered by Floci itself. */
@QuarkusTest
class CloudFrontWebsiteOriginServingTest {

    private static final String ENDPOINT = ".s3-website-us-east-1.amazonaws.com";
    private static final String HOME = "<h1>home</h1>";

    @Inject
    CloudFrontService cloudFrontService;

    @Inject
    S3Service s3Service;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String bucket;

    @BeforeEach
    void createWebsite() {
        bucket = createWebsite(name("website-origin-"), "us-east-1", HOME);
    }

    @ParameterizedTest
    @CsvSource({"us-east-1, .s3-website-us-east-1.amazonaws.com",
            "eu-central-1, .s3-website.eu-central-1.amazonaws.com",
            "cn-north-1, .s3-website.cn-north-1.amazonaws.com.cn",
            "us-east-1, .s3-website.us-east-1.localhost.floci.io"})
    void theWebsiteEndpointServesItsDocumentsAndErrors(String region, String endpoint) {
        Distribution created = createDistribution(createWebsite(name("website-region-"), region, HOME) + endpoint, "");

        viewer(created).get("/").then().statusCode(200).contentType("text/html").body(equalTo(HOME));
        viewer(created).get("/docs/").then().statusCode(200).body(equalTo("docs"));
        viewer(created).get("/missing.html").then().statusCode(404).body(equalTo("not here"));
        viewer(created).head("/index.html").then().statusCode(200)
                .header("Content-Length", String.valueOf(HOME.length()));
    }

    @Test
    void theOriginPathComesBeforeTheViewerPath() {
        Distribution created = createDistribution(bucket + ENDPOINT, "/docs");

        viewer(created).get("/index.html").then().statusCode(200).body(equalTo("docs"));
        viewer(created).get("/x/../../index.html").then().statusCode(200).body(equalTo("docs"));
    }

    @Test
    void aFolderWithoutItsSlashIsRedirected() {
        Distribution created = createDistribution(bucket + ENDPOINT, "");

        viewer(created).redirects().follow(false).get("/docs").then().statusCode(302)
                .header("Location", endsWith("/docs/"));
    }

    @Test
    void aWriteIsRefusedAndChangesNothing() {
        Distribution created = createDistribution(bucket + ENDPOINT, "");

        viewer(created).body("changed").put("/index.html").then().statusCode(405);
        viewer(created).delete("/index.html").then().statusCode(405);

        assertThat(new String(s3Service.getObject(bucket, "index.html").getData(), StandardCharsets.UTF_8),
                equalTo(HOME));
    }

    @Test
    void theWebsiteEndpointHasNoHttps() {
        Distribution created = createDistribution(bucket + ENDPOINT, "", "https-only",
                CloudFrontService.MANAGED_ALL_VIEWER_EXCEPT_HOST_HEADER_ORIGIN_REQUEST_POLICY_ID);

        viewer(created).get("/index.html").then().statusCode(504);
    }

    @Test
    void aForwardedViewerHostNamesTheBucket() {
        String alias = createWebsite(name("www-") + ".example.com", "us-east-1", "alias");
        Distribution created = createDistribution(bucket + ENDPOINT, "", "http-only",
                CloudFrontService.MANAGED_ALL_VIEWER_ORIGIN_REQUEST_POLICY_ID, alias);

        given().header("Host", alias).when().get("/").then().statusCode(200).body(equalTo("alias"));
        viewer(created).get("/").then().statusCode(404).body(containsString("The specified bucket does not exist"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"X-Forwarded-Host", "Authorization", "Content-Type"})
    void aViewerHeaderDoesNotLeadAwayFromTheBucket(String name) {
        String other = createWebsite(name("website-other-"), "us-east-1", "other");
        Distribution created = createDistribution(bucket + ENDPOINT, "");

        viewer(created).header(name, Map.of("X-Forwarded-Host", other + ENDPOINT,
                        "Authorization", EnforcementFixtures.auth("111122223333", "lambda"),
                        "Content-Type", "application/x-amz-json-1.1").get(name))
                .get("/").then().statusCode(200).body(equalTo(HOME));
    }

    @Test
    void theWebsiteEndpointIsSentNoCredentialsAndNoForwardingHeaders() {
        List<String> sent = Stream.of("Authorization", "Content-Type", "Forwarded", "If-None-Match", "Range", "Referer",
                        "X-Forwarded-For", "x-forwarded-host", "X-Forwarded-Port", "X-Forwarded-Proto",
                        "X-Forwarded-Ssl", "x-amz-request-payer")
                .filter(CloudFrontServingController::reachesWebsite).toList();

        assertEquals(List.of("If-None-Match", "Range", "Referer", "x-amz-request-payer"), sent);
    }

    @ParameterizedTest
    @ValueSource(strings = {"acl", "tagging", "uploadId=1", "versionId=none"})
    void theWebsiteEndpointReadsNoQuery(String query) {
        Distribution created = createDistribution(bucket + ENDPOINT, "");

        viewer(created).get("/index.html?" + query).then().statusCode(200).body(equalTo(HOME));
    }

    @Test
    void aBucketWithoutAWebsiteIsNotServedAtTheWebsiteEndpoint() {
        s3Service.deleteBucketWebsite(bucket);
        Distribution created = createDistribution(bucket + ENDPOINT, "");

        viewer(created).get("/index.html").then().statusCode(404)
                .body(containsString("The specified bucket does not have a website configuration."));
        viewer(created).get("/").then().statusCode(404);
    }

    @Test
    void theWebsiteEndpointOfAnotherRegionDoesNotServeTheBucket() {
        Distribution created = createDistribution(bucket + ".s3-website-us-west-2.amazonaws.com", "");

        viewer(created).get("/index.html").then().statusCode(400)
                .body(containsString("The specified bucket exists in another Region."));
    }

    @Test
    void aBucketOfAnotherPartitionOrAccountIsNotServedHere() {
        String owner = EnforcementFixtures.auth("111122223333", "s3");
        String others = name("website-others-");
        given().header("Authorization", owner).when().put("/" + others).then().statusCode(200);
        given().header("Authorization", owner).body("""
                <WebsiteConfiguration><IndexDocument><Suffix>index.html</Suffix></IndexDocument></WebsiteConfiguration>
                """).when().put("/" + others + "?website").then().statusCode(200);
        cleanup.register(() -> given().header("Authorization", owner).when().delete("/" + others));

        for (String domain : List.of(bucket + ".s3-website.cn-north-1.localhost",
                others + ".s3-website.us-east-1.localhost")) {
            viewer(createDistribution(domain, "")).get("/").then().statusCode(502);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/_floci/health", "/_localstack/health", "/docs/../_floci/health",
            "/v20180820/accesspoint"})
    void flociItselfIsNotServedUnderTheWebsite(String path) throws IOException {
        Distribution created = createDistribution(bucket + ENDPOINT, "");

        // A raw request, because the test HTTP client would resolve the dot segments itself.
        RawHttpResponse response = RawHttpResponse.exchange(RestAssured.port, "GET " + path + " HTTP/1.1\r\nHost: "
                + created.getDomainName() + "\r\nConnection: close\r\n\r\n");

        assertEquals(404, response.status());
        assertFalse(response.body().contains("\"services\""), response.body());
    }

    @Test
    void aWebSocketHandshakeIsAnsweredAsAnOrdinaryGet() {
        Distribution created = createDistribution(bucket + ENDPOINT, "");

        given().header("Host", created.getDomainName()).header("Connection", "Upgrade")
                .header("Upgrade", "websocket").header("Sec-WebSocket-Version", "13")
                .header("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==")
                .when().get("/index.html").then().statusCode(200).body(equalTo(HOME));
    }

    @Test
    void theWebsiteEndpointOfABucketThatDoesNotExistIsNotServedHere() {
        Distribution created = createDistribution("no-such-website.s3-website-us-east-1.localhost", "");

        viewer(created).get("/index.html").then().statusCode(502);
    }

    private static RequestSpecification viewer(Distribution distribution) {
        return given().header("Host", distribution.getDomainName()).urlEncodingEnabled(false).when();
    }

    private static String name(String prefix) {
        return prefix + UUID.randomUUID().toString().substring(0, 8);
    }

    private String createWebsite(String name, String region, String home) {
        s3Service.createBucket(name, region);
        s3Service.putBucketWebsite(name, new WebsiteConfiguration("index.html", "error.html"));
        Map<String, String> documents =
                Map.of("index.html", home, "docs/index.html", "docs", "error.html", "not here");
        documents.forEach((key, content) ->
                s3Service.putObject(name, key, content.getBytes(StandardCharsets.UTF_8), "text/html", Map.of()));
        cleanup.register(() -> {
            documents.keySet().forEach(key -> s3Service.deleteObject(name, key));
            s3Service.deleteBucket(name);
        });
        return name;
    }

    private Distribution createDistribution(String domain, String originPath) {
        return createDistribution(domain, originPath, "http-only",
                CloudFrontService.MANAGED_ALL_VIEWER_EXCEPT_HOST_HEADER_ORIGIN_REQUEST_POLICY_ID);
    }

    private Distribution createDistribution(String domain, String originPath, String protocolPolicy,
                                            String originRequestPolicyId, String... aliases) {
        return new CustomOriginDistributions(cloudFrontService, cleanup).create(
                CustomOriginDistributions.origin(domain, originPath, 80, 443, protocolPolicy),
                originRequestPolicyId, aliases);
    }
}
