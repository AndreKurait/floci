package io.floci.aws.services.cloudfront;

import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.S3EnforceAuthProfile;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.presigner.PresignedRequest;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.ALL_VIEWER;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.CONTENT_TYPE;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.REGION;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.bucket;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.pathAndQuery;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.presignPut;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.toDistribution;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.uploadDistribution;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.viewerSignedDistribution;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.withTamperedSignature;
import static io.floci.aws.services.cloudfront.CloudFrontS3PresignedServingTest.presignGet;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * With S3 authentication enforced, S3 verifies the presigned request the distribution forwards and
 * authorizes it as the signer, so a presigned upload to a private bucket lands and a presigned read of
 * it is served, while a tampered read is refused. It verifies the {@code Authorization} header a
 * distribution passes on the same way.
 */
@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
class CloudFrontS3PresignedEnforcedServingTest {

    @Inject
    CloudFrontService cloudFrontService;

    @Inject
    S3Service s3Service;

    @Test
    void presignedRequestsThroughTheDistributionAreAuthorizedAsTheSigner() {
        String bucket = bucket("enforced");
        Distribution distribution = uploadDistribution(cloudFrontService, s3Service, bucket);
        byte[] body = "uploaded".getBytes(StandardCharsets.UTF_8);
        PresignedRequest put = presignPut(bucket, "uploads/a.png", body.length);

        toDistribution(distribution, put).contentType(CONTENT_TYPE).body(body)
        .when()
            .put(pathAndQuery(put))
        .then()
            .statusCode(200);
        assertEquals("uploaded", new String(s3Service.getObject(bucket, "uploads/a.png").getData(),
                StandardCharsets.UTF_8));

        s3Service.putObject(bucket, "uploads/b.png", "private".getBytes(StandardCharsets.UTF_8), CONTENT_TYPE,
                Map.of());
        PresignedRequest get = presignGet(bucket, "uploads/b.png");
        toDistribution(distribution, get)
        .when()
            .get(pathAndQuery(get))
        .then()
            .statusCode(200)
            .body(equalTo("private"));
        toDistribution(distribution, get)
        .when()
            .get(withTamperedSignature(get))
        .then()
            .statusCode(403)
            .body(containsString("<Code>SignatureDoesNotMatch</Code>"));
    }

    @Test
    void s3VerifiesTheHeaderSignatureAViewerMadeForTheBucket() throws Exception {
        String bucket = bucket("header");
        Distribution distribution = viewerSignedDistribution(cloudFrontService, s3Service, bucket);
        putPage(bucket, "page.html", "page");
        putPage(bucket, "other.html", "other");
        S3RequestSigner signer = S3RequestSigner.signedAs("test", "test").inRegion(REGION);
        String origin = bucket + ".s3." + REGION + ".amazonaws.com";

        signed(distribution, signer, "GET", origin, "/page.html").get("/page.html")
                .then().statusCode(200).body(equalTo("page"));
        signed(distribution, signer, "HEAD", origin, "/page.html").head("/page.html").then().statusCode(200);
        signed(distribution, signer, "GET", origin, "/page.html?v=1").get("/page.html?v=1")
                .then().statusCode(200).body(equalTo("page"));

        String mismatch = "The request signature we calculated does not match the signature you provided.";
        signed(distribution, signer.withSignature("0".repeat(64)), "GET", origin, "/page.html").get("/page.html")
                .then().statusCode(403).body(containsString(mismatch));
        // Each is a genuine signature, over another request than the one S3 receives.
        signed(distribution, signer, "GET", distribution.getDomainName(), "/page.html").get("/page.html")
                .then().statusCode(403).body(containsString(mismatch));
        signed(distribution, signer, "GET", origin, "/page.html").get("/other.html")
                .then().statusCode(403).body(containsString(mismatch));
        signed(distribution, signer, "GET", origin, "/page.html").get("/page.html?v=1")
                .then().statusCode(403).body(containsString(mismatch));
        signed(distribution, signer, "HEAD", origin, "/page.html").get("/page.html")
                .then().statusCode(403).body(containsString(mismatch));

        signed(distribution, signer.signedAt(Instant.now().minus(Duration.ofMinutes(20))), "GET", origin, "/page.html")
                .get("/page.html").then().statusCode(403)
                .body(containsString("The difference between the request time and the server's time is too large."));
        signed(distribution, signer.withContentSha256("0".repeat(64)), "GET", origin, "/page.html")
                .get("/page.html").then().statusCode(400);
        given().header("Host", distribution.getDomainName()).header("Authorization", "Basic dmlld2VyOnB3")
                .get("/page.html").then().statusCode(400);
    }

    @Test
    void aCustomErrorPageIsNotReadWithTheViewersSignature() throws Exception {
        String bucket = bucket("errorpage");
        Distribution distribution = viewerSignedDistribution(cloudFrontService, s3Service, bucket);
        distribution.getConfig().setCustomErrorResponses(List.of(Map.of(
                "ErrorCode", "403", "ResponsePagePath", "/denied.html", "ResponseCode", "200")));
        cloudFrontService.updateDistribution(distribution.getId(), distribution.getEtag(), distribution);
        putPage(bucket, "page.html", "page");
        putPage(bucket, "denied.html", "error page");
        S3RequestSigner madeUp = S3RequestSigner.signedAs("test", "test").withSignature("0".repeat(64));

        signed(distribution, madeUp, "GET", bucket + ".s3." + REGION + ".amazonaws.com", "/page.html")
                .get("/page.html").then().statusCode(403).body(not(containsString("error page")));
    }

    @Test
    void noHeaderSignatureVerifiesWhenTheBehaviorForwardsTheViewerHost() throws Exception {
        String bucket = bucket("viewerhost");
        Distribution distribution = viewerSignedDistribution(cloudFrontService, s3Service, bucket, ALL_VIEWER);
        putPage(bucket, "page.html", "page");
        S3RequestSigner signer = S3RequestSigner.signedAs("test", "test").inRegion(REGION);

        for (String host : List.of(bucket + ".s3." + REGION + ".amazonaws.com", distribution.getDomainName())) {
            signed(distribution, signer, "GET", host, "/page.html").get("/page.html").then().statusCode(502);
        }
    }

    private void putPage(String bucket, String key, String body) {
        s3Service.putObject(bucket, key, body.getBytes(StandardCharsets.UTF_8), "text/html", Map.of());
    }

    /** A request to the distribution carrying the header signature of {@code method} on {@code pathAndQuery} of {@code host}. */
    private static RequestSpecification signed(Distribution distribution, S3RequestSigner signer, String method,
                                               String host, String pathAndQuery) throws Exception {
        return given()
                .headers(signer.headersFor(method, URI.create("http://" + host + pathAndQuery), new byte[0]))
                .header("Host", distribution.getDomainName())
                .when();
    }
}
