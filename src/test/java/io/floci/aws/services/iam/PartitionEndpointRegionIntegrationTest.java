package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * {@code aws:RequestedRegion} of a request to a service with one endpoint for its partition, whatever Region its client
 * signs it for: "Some global services, such as IAM, have a single endpoint. Because this endpoint is physically located
 * in the US East (N. Virginia) Region, IAM calls are always made to the us-east-1 Region"
 * (https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_condition-keys.html). The ARNs of what such a
 * request names are in that Region too.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class PartitionEndpointRegionIntegrationTest {

    private static final String REGION = "eu-west-1";
    private static final String EVERYTHING = EnforcementFixtures.statement("Allow", "*", "*");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = EnforcementFixtures.uniqueName("one-endpoint-");
    private String account;
    private UserCredentials user;

    @BeforeEach
    void createUser() {
        account = TestAccounts.randomId();
        user = EnforcementFixtures.createUser(cleanup, RestAssured.port, admin("iam"), name);
    }

    /** The page's example: a policy that denies everything outside one other Region has every IAM call fail. */
    @Test
    void aDenyOutsideAnotherRegionRefusesIamAndNotWhatThatRegionServes() {
        policy(EVERYTHING + "," + inRegion("Deny", "*", "StringNotEquals", REGION));

        query("iam", "ListUsers").statusCode(403).body(containsString("iam:ListUsers"),
                containsString("explicit deny"));
        query("sqs", "ListQueues").statusCode(200);
    }

    @ParameterizedTest
    @CsvSource({"us-east-1, 200", "eu-west-1, 403"})
    void iamIsAllowedInTheRegionOfItsEndpoint(String allowed, int status) {
        policy(inRegion("Allow", "iam:ListUsers", "StringEquals", allowed));

        query("iam", "ListUsers").statusCode(status);
    }

    /** A role is passed where the operation that takes it is called, although {@code iam:PassRole} is IAM's action. */
    @ParameterizedTest
    @CsvSource({"eu-west-1, 200", "us-east-1, 400"})
    void aRoleIsPassedInTheRegionOfTheOperationThatTakesIt(String allowed, int status) {
        String role = EnforcementFixtures.createRole(cleanup, RestAssured.port, account, "/", name,
                EnforcementFixtures.serviceTrust("states.amazonaws.com"),
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Deny", "*", "*")));
        policy(EnforcementFixtures.statement("Allow", "states:*", "*") + ","
                + inRegion("Allow", "iam:PassRole", "StringEquals", allowed));
        cleanup.register(() -> json(admin("states"), "AWSStepFunctions.DeleteStateMachine", "1.0",
                "{\"stateMachineArn\":\"arn:aws:states:" + REGION + ":" + account + ":stateMachine:" + name + "\"}"));

        json(EnforcementFixtures.auth(user.accessKeyId(), REGION, "states"),
                "AWSStepFunctions.CreateStateMachine", "1.0", """
                {"name":"%s","roleArn":"%s","definition":"{\\"StartAt\\":\\"P\\",\\"States\\":{\\"P\\":\
                {\\"Type\\":\\"Pass\\",\\"End\\":true}}}"}""".formatted(name, role)).statusCode(status);
    }

    /**
     * The export a request makes and the table it reads are in the Region of the only endpoint Data Exports has, so a
     * policy names them there. One that names them elsewhere names nothing, and the request gets to the check of its
     * bucket.
     */
    @ParameterizedTest
    @CsvSource({
            "us-east-1, export/*,                     explicit deny",
            "us-east-1, table/COST_AND_USAGE_REPORT,  explicit deny",
            "eu-west-1, export/*,                     ValidationException",
            "eu-west-1, table/COST_AND_USAGE_REPORT,  ValidationException"
    })
    void anExportAndItsTableAreNamedInTheRegionOfTheEndpoint(String region, String resource, String answer) {
        policy(EVERYTHING + "," + EnforcementFixtures.statement("Deny", "bcm-data-exports:CreateExport",
                "arn:aws:bcm-data-exports:" + region + ":" + account + ":" + resource));

        json(EnforcementFixtures.auth(user.accessKeyId(), REGION, "bcm-data-exports"),
                "AWSBillingAndCostManagementDataExports.CreateExport", "1.1", """
                {"Export":{"Name":"%1$s","DataQuery":{"QueryStatement":
                  "SELECT line_item_usage_amount FROM COST_AND_USAGE_REPORT"},
                "RefreshCadence":{"Frequency":"SYNCHRONOUS"},"DestinationConfigurations":{"S3Destination":{
                  "S3Bucket":"%1$s-no-bucket","S3Prefix":"exports","S3Region":"us-east-1","S3OutputConfigurations":{
                    "Format":"PARQUET","Compression":"PARQUET","OutputType":"CUSTOM",
                    "Overwrite":"OVERWRITE_REPORT"}}}}}""".formatted(name))
                .statusCode(400).body(containsString(answer));
    }

    private String admin(String service) {
        return EnforcementFixtures.auth(account, REGION, service);
    }

    private void policy(String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, admin("iam"), name, "p",
                EnforcementFixtures.policyOf(statements));
    }

    private static String inRegion(String effect, String action, String operator, String region) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"Resource\":\"*\",\"Condition\":"
                + EnforcementFixtures.condition(operator, "aws:RequestedRegion", region) + "}";
    }

    private ValidatableResponse query(String service, String action) {
        return EnforcementFixtures.query(RestAssured.port,
                EnforcementFixtures.auth(user.accessKeyId(), REGION, service), action);
    }

    private static ValidatableResponse json(String authorization, String target, String version, String body) {
        return given().header("Authorization", authorization)
                .header("X-Amz-Target", target)
                .contentType("application/x-amz-json-" + version)
                .body(body)
                .when().post("/")
                .then();
    }
}
