package io.floci.aws.services.athena;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * How {@code StartQueryExecution} uses the work group a query names, as Athena (engine version 3) answers: it
 * refuses one that does not exist or is disabled, and writes the result where the work group and the query say.
 */
@QuarkusTest
class AthenaQueryWorkGroupIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    /** A Region of this class's own, so the work groups it leaves are in no other test's listing. */
    private static final String AUTHORIZATION =
            "AWS4-HMAC-SHA256 Credential=test/20261203/me-central-1/athena/aws4_request";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static ValidatableResponse call(String action, String body) {
        return given()
            .header("Authorization", AUTHORIZATION)
            .header("X-Amz-Target", "AmazonAthena." + action)
            .contentType(CONTENT_TYPE)
            .body(body)
        .when()
            .post("/")
        .then();
    }

    private static void createWorkGroup(String name, boolean enforced, String outputLocation) {
        String result = outputLocation == null ? ""
                : ", \"ResultConfiguration\": { \"OutputLocation\": \"" + outputLocation + "\" }";
        call("CreateWorkGroup", "{ \"Name\": \"" + name + "\", \"Configuration\": { "
                + "\"EnforceWorkGroupConfiguration\": " + enforced + result + " } }").statusCode(200);
    }

    /** Starts {@code SELECT 1} in {@code workGroup} and returns the result object the execution reports. */
    private static String outputLocationOf(String workGroup, String queryLocation) {
        String result = queryLocation == null ? ""
                : ", \"ResultConfiguration\": { \"OutputLocation\": \"" + queryLocation + "\" }";
        String id = call("StartQueryExecution", "{ \"QueryString\": \"SELECT 1\", \"WorkGroup\": \""
                + workGroup + "\"" + result + " }").statusCode(200).extract().path("QueryExecutionId");
        String location = call("GetQueryExecution", "{ \"QueryExecutionId\": \"" + id + "\" }")
                .statusCode(200)
                .body("QueryExecution.WorkGroup", equalTo(workGroup))
                .extract().path("QueryExecution.ResultConfiguration.OutputLocation");
        return location.replace(id, "<id>");
    }

    @Test
    void aQueryInAWorkGroupThatDoesNotExistIsRefusedWithoutNamingIt() {
        call("StartQueryExecution", "{ \"QueryString\": \"SELECT 1\", \"WorkGroup\": \"query-wg-missing\" }")
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"))
            .body("message", equalTo("WorkGroup is not found."))
            .body("AthenaErrorCode", equalTo("INVALID_INPUT"));
    }

    /** Athena looks the work group up before it reads the statement. */
    @Test
    void theWorkGroupIsCheckedBeforeTheStatement() {
        call("StartQueryExecution", "{ \"QueryString\": \"SELECT 1; SELECT 2\", \"WorkGroup\": \"query-wg-missing\" }")
            .statusCode(400)
            .body("message", equalTo("WorkGroup is not found."))
            .body("AthenaErrorCode", equalTo("INVALID_INPUT"));
    }

    @Test
    void aQueryInADisabledWorkGroupIsRefused() {
        createWorkGroup("query-wg-disabled", false, "s3://query-wg-bucket/disabled/");
        call("UpdateWorkGroup", "{ \"WorkGroup\": \"query-wg-disabled\", \"State\": \"DISABLED\" }").statusCode(200);

        call("StartQueryExecution", "{ \"QueryString\": \"SELECT 1\", \"WorkGroup\": \"query-wg-disabled\","
                + " \"ResultConfiguration\": { \"OutputLocation\": \"s3://query-wg-bucket/query/\" } }")
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"))
            .body("message", equalTo("WorkGroup query-wg-disabled is disabled."))
            .body("AthenaErrorCode", equalTo("INVALID_INPUT"));
    }

    @Test
    void aWorkGroupThatEnforcesItsConfigurationOverridesTheQuerysLocation() {
        createWorkGroup("query-wg-enforced", true, "s3://query-wg-bucket/enforced/");

        Assertions.assertEquals("s3://query-wg-bucket/enforced/<id>.csv", outputLocationOf("query-wg-enforced", null));
        Assertions.assertEquals("s3://query-wg-bucket/enforced/<id>.csv",
                outputLocationOf("query-wg-enforced", "s3://query-wg-bucket/query/"));
    }

    @Test
    void aWorkGroupThatDoesNotEnforceItsConfigurationYieldsToTheQuerysLocation() {
        createWorkGroup("query-wg-open", false, "s3://query-wg-bucket/open/");

        Assertions.assertEquals("s3://query-wg-bucket/open/<id>.csv", outputLocationOf("query-wg-open", null));
        Assertions.assertEquals("s3://query-wg-bucket/query/<id>.csv",
                outputLocationOf("query-wg-open", "s3://query-wg-bucket/query/"));
        Assertions.assertEquals("s3://query-wg-bucket/query2/<id>.csv",
                outputLocationOf("query-wg-open", "s3://query-wg-bucket/query2"));
    }

    /**
     * "If the client-side settings are not set, the workgroup-wide settings apply", and "Workgroup settings override
     * any client-side settings" where they are enforced (Athena user guide, "Override client-side settings").
     */
    @Test
    void aQuerysResultsAreEncryptedAsItAsksOrElseAsItsWorkGroupDoes() {
        String ofGroup = "{ \"EncryptionOption\": \"SSE_KMS\", \"KmsKey\": \"group-key\" }";
        String ofQuery = "{ \"EncryptionOption\": \"SSE_KMS\", \"KmsKey\": \"query-key\" }";
        for (boolean enforced : new boolean[] {true, false}) {
            String name = "query-wg-encrypted-" + enforced;
            call("CreateWorkGroup", "{ \"Name\": \"" + name + "\", \"Configuration\": { "
                    + "\"EnforceWorkGroupConfiguration\": " + enforced + ", \"ResultConfiguration\": { "
                    + "\"OutputLocation\": \"s3://query-wg-bucket/encrypted/\", \"EncryptionConfiguration\": "
                    + ofGroup + " } } }").statusCode(200);

            Assertions.assertEquals("group-key", keyOf(name, "{}"));
            Assertions.assertEquals("group-key",
                    keyOf(name, "{ \"OutputLocation\": \"s3://query-wg-bucket/query/\" }"));
            Assertions.assertEquals(enforced ? "group-key" : "query-key",
                    keyOf(name, "{ \"EncryptionConfiguration\": " + ofQuery + " }"));
        }
        call("CreateWorkGroup", "{ \"Name\": \"query-wg-encrypted-only\", \"Configuration\": { "
                + "\"EnforceWorkGroupConfiguration\": true, \"ResultConfiguration\": { "
                + "\"EncryptionConfiguration\": " + ofGroup + " } } }").statusCode(200);
        Assertions.assertEquals("group-key", keyOf("query-wg-encrypted-only", "{ \"OutputLocation\": "
                + "\"s3://query-wg-bucket/query/\", \"EncryptionConfiguration\": " + ofQuery + " }"));
    }

    @Test
    void aQueryWithAnEncryptionOptionAthenaDoesNotHaveIsRefused() {
        for (String encryption : List.of("{}", "{ \"EncryptionOption\": \"SSE_C\" }")) {
            call("StartQueryExecution", "{ \"QueryString\": \"SELECT 1\", \"ResultConfiguration\": { "
                    + "\"EncryptionConfiguration\": " + encryption + " } }")
                    .statusCode(400).body("__type", equalTo("InvalidRequestException"));
        }
    }

    @Test
    void aQuerysResultsHaveTheExpectedOwnerAndAclItAsksForOrElseItsWorkGroups() {
        call("CreateWorkGroup", "{ \"Name\": \"query-wg-owner\", \"Configuration\": { "
                + "\"EnforceWorkGroupConfiguration\": false, \"ResultConfiguration\": { \"OutputLocation\": "
                + "\"s3://query-wg-owned/\", \"ExpectedBucketOwner\": \"000000000000\", \"AclConfiguration\": "
                + "{ \"S3AclOption\": \"BUCKET_OWNER_FULL_CONTROL\" } } } }").statusCode(200);

        executionOf("query-wg-owner", "{}").rootPath("QueryExecution")
                .body("Status.State", equalTo("SUCCEEDED"))
                .body("ResultConfiguration.ExpectedBucketOwner", equalTo("000000000000"))
                .body("ResultConfiguration.AclConfiguration.S3AclOption", equalTo("BUCKET_OWNER_FULL_CONTROL"));
        // The bucket is this account's.
        executionOf("query-wg-owner", "{ \"ExpectedBucketOwner\": \"111122223333\" }").rootPath("QueryExecution")
                .body("Status.State", equalTo("FAILED"))
                .body("Status.StateChangeReason", equalTo("Access Denied"))
                .body("ResultConfiguration.ExpectedBucketOwner", equalTo("111122223333"));
    }

    /** The execution of {@code SELECT 1} in {@code workGroup}, as GetQueryExecution answers it. */
    private static ValidatableResponse executionOf(String workGroup, String resultConfiguration) {
        String id = call("StartQueryExecution", "{ \"QueryString\": \"SELECT 1\", \"WorkGroup\": \"" + workGroup
                + "\", \"ResultConfiguration\": " + resultConfiguration + " }")
                .statusCode(200).extract().path("QueryExecutionId");
        return call("GetQueryExecution", "{ \"QueryExecutionId\": \"" + id + "\" }").statusCode(200);
    }

    /** The KMS key the execution of {@code SELECT 1} in {@code workGroup} reports for its results. */
    private static String keyOf(String workGroup, String resultConfiguration) {
        return executionOf(workGroup, resultConfiguration)
                .body("QueryExecution.ResultConfiguration.EncryptionConfiguration.EncryptionOption", equalTo("SSE_KMS"))
                .extract().path("QueryExecution.ResultConfiguration.EncryptionConfiguration.KmsKey");
    }

    /** Athena refuses such a query; Floci writes its result to a bucket of its own. */
    @Test
    void aQueryWithALocationInNeitherPlaceIsWrittenToFlocisOwnBucket() {
        createWorkGroup("query-wg-bare", true, null);

        Assertions.assertEquals("s3://floci-athena-results/results/<id>.csv", outputLocationOf("query-wg-bare", null));
        Assertions.assertEquals("s3://query-wg-bucket/query/<id>.csv",
                outputLocationOf("query-wg-bare", "s3://query-wg-bucket/query/"));
    }
}
