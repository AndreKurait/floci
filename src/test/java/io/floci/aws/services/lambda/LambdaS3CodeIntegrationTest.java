package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies that Lambda CreateFunction and UpdateFunctionCode accept
 * Code.S3Bucket + Code.S3Key as an alternative to an inline ZipFile.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LambdaS3CodeIntegrationTest {

    private static final String BUCKET = "lambda-code-bucket";
    private static final String KEY    = "functions/hello-s3.zip";
    private static final String KEY_V2 = "functions/hello-s3-v2.zip";
    private static final String FN     = "hello-s3";

    @TestHTTPResource("/")
    URI endpoint;

    // ── setup ─────────────────────────────────────────────────────────────────

    @Test
    @Order(1)
    void createS3Bucket() {
        given()
        .when()
            .put("/" + BUCKET)
        .then()
            .statusCode(200);
    }

    @Test
    @Order(2)
    void uploadCodeZipToS3() throws Exception {
        byte[] zip = LambdaCodeFixtures.nodeJsZip("exports.handler = async (e) => ({ statusCode: 200, body: 's3-v1' });");
        given()
            .contentType("application/octet-stream")
            .body(zip)
        .when()
            .put("/" + BUCKET + "/" + KEY)
        .then()
            .statusCode(200);
    }

    // ── CreateFunction with S3 code ───────────────────────────────────────────

    @Test
    @Order(3)
    void createFunctionFromS3Code() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "FunctionName": "%s",
                    "Runtime": "nodejs20.x",
                    "Role": "arn:aws:iam::000000000000:role/lambda-role",
                    "Handler": "index.handler",
                    "Code": {
                        "S3Bucket": "%s",
                        "S3Key": "%s"
                    }
                }
                """.formatted(FN, BUCKET, KEY))
        .when()
            .post("/2015-03-31/functions")
        .then()
            .statusCode(201)
            .body("FunctionName", equalTo(FN))
            .body("State", equalTo("Active"))
            .body("CodeSize", greaterThan(0));
    }

    @Test
    @Order(4)
    void getFunctionShowsCodeSize() {
        given()
        .when()
            .get("/2015-03-31/functions/" + FN)
        .then()
            .statusCode(200)
            .body("Configuration.FunctionName", equalTo(FN))
            .body("Configuration.CodeSize", greaterThan(0));
    }

    // ── UpdateFunctionCode with S3 code ───────────────────────────────────────

    @Test
    @Order(5)
    void uploadUpdatedCodeZipToS3() throws Exception {
        byte[] zip = LambdaCodeFixtures.nodeJsZip("exports.handler = async (e) => ({ statusCode: 200, body: 's3-v2' });");
        given()
            .contentType("application/octet-stream")
            .body(zip)
        .when()
            .put("/" + BUCKET + "/" + KEY_V2)
        .then()
            .statusCode(200);
    }

    @Test
    @Order(6)
    void updateFunctionCodeFromS3() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "S3Bucket": "%s",
                    "S3Key": "%s"
                }
                """.formatted(BUCKET, KEY_V2))
        .when()
            .put("/2015-03-31/functions/" + FN + "/code")
        .then()
            .statusCode(200)
            .body("FunctionName", equalTo(FN))
            .body("CodeSize", greaterThan(0));
    }

    // ── Error: S3 object not found ─────────────────────────────────────────────

    @Test
    @Order(7)
    void createFunctionFromMissingS3Object_returns400() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "FunctionName": "fn-missing-s3",
                    "Runtime": "nodejs20.x",
                    "Role": "arn:aws:iam::000000000000:role/lambda-role",
                    "Handler": "index.handler",
                    "Code": {
                        "S3Bucket": "%s",
                        "S3Key": "does-not-exist.zip"
                    }
                }
                """.formatted(BUCKET))
        .when()
            .post("/2015-03-31/functions")
        .then()
            .statusCode(400);
    }

    // ── Another account's function ─────────────────────────────────────────────

    /**
     * Each account has its own bucket of a name here, so a caller's is not the function owner's: an update of another
     * account's function takes the caller's object, and the owner's of that name, which the caller did not read, does
     * not follow it through the reactive sync.
     */
    @Test
    @Order(8)
    void anUpdateFromAnotherAccountReadsThatAccountsBucketAndLinksTheFunctionToNone() throws Exception {
        String caller = "741681410051";
        String owner = "741681410052";
        String name = "cross-account-code";
        putCode(owner, "owner-1", true);
        String callersCode = putCode(caller, "caller", true);
        try (LambdaClient ownersLambda = lambda(owner); LambdaClient callersLambda = lambda(caller)) {
            String arn = ownersLambda.createFunction(r -> r.functionName(name).runtime("nodejs22.x")
                    .handler("index.handler").role("arn:aws:iam::" + owner + ":role/lambda-role")
                    .code(code -> code.s3Bucket(BUCKET).s3Key(KEY))).functionArn();
            assertEquals(putCode(owner, "owner-2", false), codeSha256(ownersLambda, name));

            callersLambda.updateFunctionCode(r -> r.functionName(arn).s3Bucket(BUCKET).s3Key(KEY));
            assertEquals(callersCode, codeSha256(ownersLambda, name));

            putCode(owner, "owner-3", false);
            assertEquals(callersCode, codeSha256(ownersLambda, name));
            ownersLambda.deleteFunction(r -> r.functionName(name));
        }
    }

    /** Puts a package at {@link #KEY} of the account's {@link #BUCKET} and returns the CodeSha256 of a function of it. */
    private String putCode(String account, String result, boolean createBucket) throws NoSuchAlgorithmException {
        byte[] zip = LambdaCodeFixtures.nodeJsZip("exports.handler = async () => '" + result + "';");
        try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, Region.US_EAST_1,
                endpoint)) {
            if (createBucket) {
                s3.createBucket(r -> r.bucket(BUCKET));
            }
            s3.putObject(r -> r.bucket(BUCKET).key(KEY), RequestBody.fromBytes(zip));
        }
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(zip));
    }

    private LambdaClient lambda(String account) {
        return AwsTestClients.create(LambdaClient.builder(), account, Region.US_EAST_1, endpoint);
    }

    private static String codeSha256(LambdaClient lambda, String function) {
        return lambda.getFunctionConfiguration(r -> r.functionName(function)).codeSha256();
    }

    // ── cleanup ───────────────────────────────────────────────────────────────

    @Test
    @Order(10)
    void deleteFunction() {
        given()
        .when()
            .delete("/2015-03-31/functions/" + FN)
        .then()
            .statusCode(204);
    }
}
