package io.floci.aws.services.lambda;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.testing.ContainerBackedEc2Profile;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;

/**
 * With asynchronous reactive S3 sync, the re-deploy runs on a background thread with no request of
 * its own, so it must read the object in the uploader's account rather than the default one.
 */
@QuarkusTest
@TestProfile(ContainerBackedEc2Profile.class)
class LambdaAsyncReactiveSyncIntegrationTest {

    private static final String ACCOUNT = "000000000021";
    private static final String S3_AUTH =
            "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260215/us-east-1/s3/aws4_request, SignedHeaders=host, Signature=abc";
    private static final String LAMBDA_AUTH =
            "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260215/us-east-1/lambda/aws4_request, SignedHeaders=host, Signature=abc";
    private static final String BUCKET = "async-reactive-sync-bucket";
    private static final String KEY = "function.zip";
    private static final String FN = "async-reactive-sync-fn";
    private static final String UPDATER = "000000000022";

    @Inject
    LambdaService lambdaService;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void uploadFromANonDefaultAccountRedeploysTheFunctionInTheBackground() throws Exception {
        byte[] v1 = LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'v1';");
        byte[] v2 = LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'v2';");
        given().header("Authorization", S3_AUTH).when().put("/" + BUCKET).then().statusCode(200);
        given().header("Authorization", S3_AUTH).body(v1).when().put("/" + BUCKET + "/" + KEY).then().statusCode(200);
        given()
            .header("Authorization", LAMBDA_AUTH)
            .contentType("application/json")
            .body("""
                {
                    "FunctionName": "%s",
                    "Runtime": "nodejs20.x",
                    "Role": "arn:aws:iam::%s:role/role",
                    "Handler": "index.handler",
                    "Code": {
                        "S3Bucket": "%s",
                        "S3Key": "%s"
                    }
                }
                """.formatted(FN, ACCOUNT, BUCKET, KEY))
        .when()
            .post("/2015-03-31/functions")
        .then()
            .statusCode(201)
            .body("CodeSha256", equalTo(sha256(v1)));

        given().header("Authorization", S3_AUTH).body(v2).when().put("/" + BUCKET + "/" + KEY).then().statusCode(200);

        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100))
                .pollDelay(Duration.ZERO)
                .untilAsserted(() ->
                    given()
                        .header("Authorization", LAMBDA_AUTH)
                    .when()
                        .get("/2015-03-31/functions/" + FN + "/configuration")
                    .then()
                        .statusCode(200)
                        .body("LastUpdateStatus", equalTo("Successful"))
                        .body("CodeSha256", equalTo(sha256(v2))));
    }

    /**
     * A sync queued before another account updated the function from its own bucket of the same name starts once the
     * update is made, and leaves the code that account deployed, whether or not its bucket is still there.
     */
    @ParameterizedTest(name = "bucket removed {0}")
    @ValueSource(booleans = {false, true})
    void anUploadQueuedBeforeAnotherAccountsUpdateLeavesTheCodeItDeployed(boolean bucketRemoved) throws Exception {
        byte[] deployed = LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'deployed';");
        String bucket = "async-reactive-sync-shared-name";
        String function = LambdaRestFixtures.createFunction(cleanup, ACCOUNT, "async-reactive-sync-shared-fn");
        LambdaRestFixtures.putCode(cleanup, ACCOUNT, bucket, KEY,
                LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'first';"));
        LambdaRestFixtures.putCode(cleanup, UPDATER, bucket, KEY, deployed);
        LambdaRestFixtures.updateCodeFromS3(ACCOUNT, function, bucket, KEY, false).then().statusCode(200);

        // Holding the function's lock keeps the upload's sync queued behind the update.
        synchronized (lambdaService.lockForConcurrencyOp(function)) {
            LambdaRestFixtures.putCode(cleanup, ACCOUNT, bucket, KEY,
                    LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'uploaded';"));
            configuration(function).body("LastUpdateStatus", equalTo("InProgress"));
            RequestScopes.callAs(UPDATER, LambdaRestFixtures.REGION, () -> lambdaService.updateFunctionCode(
                    LambdaRestFixtures.REGION, function, Map.of("S3Bucket", bucket, "S3Key", KEY), null));
            if (bucketRemoved) {
                EnforcementFixtures.removeBucket(RestAssured.port, LambdaRestFixtures.authorization(UPDATER, "s3"),
                        bucket);
            }
        }

        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                configuration(function).body("LastUpdateStatus", equalTo("Successful")));
        configuration(function).body("CodeSha256", equalTo(sha256(deployed)));
    }

    private static ValidatableResponse configuration(String function) {
        return LambdaRestFixtures.lambda(ACCOUNT).get("/2015-03-31/functions/{name}/configuration", function)
                .then().statusCode(200);
    }

    private static String sha256(byte[] data) throws Exception {
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
