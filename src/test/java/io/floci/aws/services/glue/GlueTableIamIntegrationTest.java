package io.floci.aws.services.glue;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/** What a caller of CreateTable and UpdateTable needs. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class GlueTableIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void theTableARequestNamesItselfIsTheOneCheckedAndWritten() {
        String database = EnforcementFixtures.uniqueName("named_").replace('-', '_');
        String user = EnforcementFixtures.uniqueName("table-user-");
        String own = "arn:aws:glue:us-east-1:" + ACCOUNT + ":";
        String caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        call(ACCOUNT, "CreateDatabase", "{'DatabaseInput':{'Name':'%s'}}".formatted(database)).statusCode(200);
        cleanup.register(() -> call(ACCOUNT, "DeleteDatabase", "{'Name':'%s'}".formatted(database)));
        call(ACCOUNT, "CreateTable", "{'DatabaseName':'%s','TableInput':{'Name':'theirs'}}".formatted(database))
                .statusCode(200);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "p", policyOf(
                statement("Allow", "glue:*", "*") + "," + statement("Deny", "glue:*",
                        own + "table/" + database + "/theirs") + "," + statement("Deny", "glue:*",
                        own + "table/" + database + "/refused")));

        String two = "{'DatabaseName':'%s','Name':'%s','TableInput':{'Name':'%s','Description':'%s'}}";
        call(caller, "CreateTable", two.formatted(database, "refused", "mine", "created")).statusCode(400)
                .body("message", containsString("table/" + database + "/refused"));
        call(caller, "CreateTable", two.formatted(database, "mine", "refused", "created")).statusCode(200);
        call(ACCOUNT, "GetTables", "{'DatabaseName':'%s'}".formatted(database)).statusCode(200)
                .body("TableList.Name", contains("mine", "theirs"));

        call(caller, "UpdateTable", two.formatted(database, "theirs", "mine", "updated")).statusCode(400)
                .body("message", containsString("table/" + database + "/theirs"));
        call(caller, "UpdateTable", two.formatted(database, "mine", "theirs", "updated")).statusCode(200);
        describe(database, "mine").body("Table.Description", equalTo("updated"));
        describe(database, "theirs").body("Table.Description", nullValue());
    }

    private static ValidatableResponse describe(String database, String table) {
        return call(ACCOUNT, "GetTable", "{'DatabaseName':'%s','Name':'%s'}".formatted(database, table))
                .statusCode(200);
    }

    private static ValidatableResponse call(String accessKey, String action, String request) {
        return given().header("Authorization", auth(accessKey, "glue")).header("X-Amz-Target", "AWSGlue." + action)
                .contentType("application/x-amz-json-1.1").body(request.replace('\'', '"')).when().post("/").then();
    }
}
