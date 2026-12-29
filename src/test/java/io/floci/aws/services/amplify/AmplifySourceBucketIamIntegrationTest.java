package io.floci.aws.services.amplify;

import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.ZipFixtures;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A deployment from S3 is made where the policies of its bucket and of its files' KMS key let Amplify read them, as
 * the user guide grants it. The refusals are those AWS's emulator evaluation suite recorded, {@code amplify__s3}.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AmplifySourceBucketIamIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String NOT_GRANTED =
            "The bucket policy is either missing or has insufficient permissions for this operation";
    private static final String NO_OBJECT =
            "The provided S3 source URL is not valid, please make sure the specified bucket and object exists.";
    private static final String NO_INDEX =
            "The bucket must have an index.html file at the path provided in the sourceUrl";
    private static final String READ = "s3:GetObject";
    private static final String LIST = "s3:ListBucket";
    private static final String PREFIX = "BUCKET_PREFIX";
    private static final String ZIP = "ZIP";
    /** What the bucket of the recorded refusal has for a policy, which grants nothing. */
    private static final String TLS_ONLY = """
            {"Effect":"Deny","Principal":{"AWS":"*"},"Action":"s3:*",
             "Resource":["arn:aws:s3:::%1$s","arn:aws:s3:::%1$s/*"],
             "Condition":{"Bool":{"aws:SecureTransport":"false"}}}""";

    @Inject
    S3Service s3;

    @Inject
    KmsService kms;

    private final String bucket = "amplify-source-" + System.nanoTime();
    private String appId;

    @BeforeEach
    void storeTheSiteAndMakeItsApp() throws IOException {
        s3.createBucket(bucket, REGION);
        store("src/index.html", "<html></html>".getBytes(StandardCharsets.UTF_8));
        store("src/styles/main.css", "body{}".getBytes(StandardCharsets.UTF_8));
        store("site.zip", ZipFixtures.zipOf("index.html", "<html></html>"));
        appId = amplify().body("{\"name\":\"source-iam\"}").when().post("/apps")
                .then().statusCode(200).extract().path("app.appId");
        for (String name : List.of("main", "other")) {
            amplify().body("{\"branchName\":\"" + name + "\"}").when().post("/apps/" + appId + "/branches")
                    .then().statusCode(200);
        }
    }

    @AfterEach
    void deleteTheApp() {
        amplify().when().delete("/apps/" + appId).then().statusCode(200);
    }

    @Test
    void deploymentIsRefusedWhileTheBucketsPolicyDoesNotLetAmplifyReadIt() {
        assertRefused("src/", PREFIX);
        assertRefused("site.zip", ZIP);
        policy(TLS_ONLY.formatted(bucket));
        assertRefused("src/", PREFIX);
        assertRefused("site.zip", ZIP);
        amplify().when().get("/apps/" + appId + "/branches/main/jobs").then().statusCode(200)
                .body("jobSummaries", empty());

        policy(TLS_ONLY.formatted(bucket), grant(List.of(READ, LIST)));
        assertEquals("SUCCEED", deployed("src/", PREFIX).getString("job.summary.status"));

        // Asked anew each time, not remembered from the deployment before.
        policy(TLS_ONLY.formatted(bucket));
        assertRefused("src/", PREFIX);
    }

    @Test
    void prefixIsDeployedOnlyWhereAmplifyMayListItToo() {
        policy(grant(List.of(READ)));
        JsonPath job = deployed("src/", PREFIX);
        assertEquals("FAILED", job.getString("job.summary.status"));
        assertEquals(NOT_GRANTED, job.getString("job.steps[0].statusReason"));
        assertEquals("SUCCEED", deployed("site.zip", ZIP).getString("job.summary.status"));

        policy(grant(List.of(LIST)));
        assertRefused("src/", PREFIX);

        policy(grant(List.of(READ, LIST)));
        assertEquals("SUCCEED", deployed("src/", PREFIX).getString("job.summary.status"));
    }

    @Test
    void missingFileIsToldOnlyWhereAmplifyMayReadAndListTheBucket() {
        assertRefused("gone.zip", ZIP);
        policy(grant(List.of(READ)));
        assertRefused("gone.zip", ZIP);
        assertRefused("", PREFIX);

        policy(grant(List.of(READ, LIST)));
        start("gone.zip", ZIP).statusCode(400).body("message", equalTo(NO_OBJECT));
        start("", PREFIX).statusCode(400).body("message", equalTo(NO_INDEX));
    }

    @Test
    void grantCanNameTheAccountTheBranchAndThePrefix() {
        String main = condition(ACCOUNT, "main");
        policy(grant(List.of(READ), main), grant(List.of(LIST), main + ",\"s3:prefix\":\"src/\""));
        assertEquals("SUCCEED", deployed("src/", PREFIX).getString("job.summary.status"));

        policy(grant(List.of(READ), main), grant(List.of(LIST), main + ",\"s3:prefix\":\"docs/\""));
        assertEquals("FAILED", deployed("src/", PREFIX).getString("job.summary.status"));

        store("index.html", "<html></html>".getBytes(StandardCharsets.UTF_8));
        policy(grant(List.of(READ), main), grant(List.of(LIST), main + ",\"s3:prefix\":\"\""));
        assertEquals("SUCCEED", deployed("", PREFIX).getString("job.summary.status"));

        for (String another : List.of(condition(ACCOUNT, "other"), condition("111122223333", "main"))) {
            policy(grant(List.of(READ, LIST), another));
            assertRefused("src/", PREFIX);
        }
    }

    @Test
    void encryptedFilesAreDeployedOnlyWhereTheirKeysPolicyLetsAmplifyDecryptThem() {
        KmsKey key = kms.createKey(bucket, REGION);
        encrypted("src/styles/main.css", key);
        policy(grant(List.of(READ, LIST)));
        JsonPath job = deployed("src/", PREFIX);
        assertEquals("FAILED", job.getString("job.summary.status"));
        assertEquals(NOT_GRANTED, job.getString("job.steps[0].statusReason"));
        encrypted("src/index.html", key);
        assertRefused("src/", PREFIX);

        kms.putKeyPolicy(key.getKeyId(), """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::000000000000:root"},"Action":"kms:*",
                   "Resource":"*"},
                  {"Effect":"Allow","Principal":{"Service":"amplify.amazonaws.com"},
                   "Action":"kms:Decrypt","Resource":"*"}]}""", REGION);
        assertEquals("SUCCEED", deployed("src/", PREFIX).getString("job.summary.status"));
    }

    private void assertRefused(String key, String type) {
        start(key, type).statusCode(401).body("__type", equalTo("UnauthorizedException"))
                .body("message", equalTo(NOT_GRANTED));
    }

    private JsonPath deployed(String key, String type) {
        String job = "/apps/" + appId + "/branches/main/jobs/"
                + start(key, type).statusCode(200).extract().path("jobSummary.jobId");
        return await().atMost(Duration.ofSeconds(30)).until(
                () -> amplify().when().get(job).then().statusCode(200).extract().jsonPath(),
                found -> found.get("job.summary.endTime") != null);
    }

    private ValidatableResponse start(String key, String type) {
        return amplify().body("{\"sourceUrl\":\"s3://" + bucket + "/" + key + "\",\"sourceUrlType\":\"" + type + "\"}")
                .when().post("/apps/" + appId + "/branches/main/deployments/start").then();
    }

    private void store(String key, byte[] content) {
        s3.putObject(bucket, key, content, "application/octet-stream", Map.of());
    }

    private void encrypted(String key, KmsKey with) {
        given().header("Authorization", auth(ACCOUNT, "s3"))
                .header("x-amz-server-side-encryption", "aws:kms")
                .header("x-amz-server-side-encryption-aws-kms-key-id", with.getArn())
                .contentType("text/plain").body("a{}")
                .put("/" + bucket + "/" + key).then().statusCode(200);
    }

    private void policy(String... statements) {
        s3.putBucketPolicy(bucket,
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}");
    }

    private String grant(List<String> actions) {
        return grant(actions, "\"aws:SourceAccount\":\"" + ACCOUNT + "\"");
    }

    private String grant(List<String> actions, String equal) {
        return """
                {"Effect":"Allow","Principal":{"Service":"amplify.amazonaws.com"},"Action":["%1$s"],
                 "Resource":["arn:aws:s3:::%2$s","arn:aws:s3:::%2$s/*"],"Condition":{"StringEquals":{%3$s}}}"""
                .formatted(String.join("\",\"", actions), bucket, equal);
    }

    /** The user guide: "the aws:SourceArn must be a URL-encoded (percent-encoding) branch ARN". */
    private String condition(String account, String branch) {
        return "\"aws:SourceAccount\":\"" + account + "\",\"aws:SourceArn\":\"arn%3Aaws%3Aamplify%3A" + REGION + "%3A"
                + account + "%3Aapps%2F" + appId + "%2Fbranches%2F" + branch + "\"";
    }

    private static RequestSpecification amplify() {
        return given().filter(AwsRequestSigner.signedAs("test", "test", "amplify")).contentType("application/json");
    }
}
