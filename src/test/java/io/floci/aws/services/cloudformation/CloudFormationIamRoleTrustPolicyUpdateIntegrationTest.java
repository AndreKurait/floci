package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression for github.com/floci-io/floci/issues/2084: updating a stack that changes an
 * existing {@code AWS::IAM::Role}'s {@code AssumeRolePolicyDocument} silently dropped the new
 * trust policy — the role-adoption path (triggered by {@code EntityAlreadyExists} on retry/update)
 * never applied the template's current document, even though the stack reported UPDATE_COMPLETE.
 * IAM/CloudFormation are pure JVM services (Query API, XML response); no containers, Docker-free.
 */
@QuarkusTest
class CloudFormationIamRoleTrustPolicyUpdateIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String IAM_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/iam/aws4_request";

    @Inject
    IamService iamService;

    private static String stackWithTrustPolicy(String roleName, String principalService) {
        return """
                {
                  "Resources": {
                    "Role": {
                      "Type": "AWS::IAM::Role",
                      "Properties": {
                        "RoleName": "%s",
                        "AssumeRolePolicyDocument": {
                          "Version": "2012-10-17",
                          "Statement": [{
                            "Effect": "Allow",
                            "Principal": {"Service": "%s"},
                            "Action": "sts:AssumeRole"
                          }]
                        }
                      }
                    }
                  }
                }
                """.formatted(roleName, principalService);
    }

    private static void createStack(String stackName, String template) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static void updateStack(String stackName, String template) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "UpdateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static void assertStackStatus(String stackName, String status) {
        CfnStackWaits.awaitStatus(stackName, status, CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>" + status + "</StackStatus>"));
    }

    /** A stack whose role's trust policy leaves out an element is rolled back, and there is no role. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "\"Effect\": \"Allow\", | Missing required field Effect",
            ", \"Action\": \"sts:AssumeRole\" | Missing required field Action"})
    void aRoleWhoseTrustPolicyLeavesOutAnElementIsNotCreated(String element, String message) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "trust-policy-element-" + suffix;
        String roleName = "trust-policy-element-role-" + suffix;
        String template = stackWithTrustPolicy(roleName, "lambda.amazonaws.com").replaceAll("\\s+", " ");
        assertTrue(template.contains(element), template);

        createStack(stackName, template.replace(element, ""));
        assertStackStatus(stackName, "ROLLBACK_COMPLETE");

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStackEvents")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString(message));
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "GetRole")
            .formParam("RoleName", roleName)
        .when()
            .post("/")
        .then()
            .statusCode(404);
    }

    /**
     * A role for GitHub Actions says whose workflows it is for. One an earlier Floci stored without saying so stays as
     * it is while the stack changes another setting of the role: IAM's guide says such controls "will not be evaluated
     * by IAM for existing OIDC role trust policies".
     */
    @Test
    void aRoleForASharedProviderSaysWhoseUsersItIsFor() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String provider = "token.actions.githubusercontent.com";
        String subject = "\"Condition\": {\"StringLike\": {\"" + provider + ":sub\": \"repo:acme/*\"}}, ";
        String roleName = "shared-provider-role-" + suffix;
        String scoped = stackWithTrustPolicy(roleName, "").replaceAll("\\s+", " ")
                .replace("{\"Service\": \"\"}, \"Action\": \"sts:AssumeRole\"", "{\"Federated\": "
                        + "\"arn:aws:iam::000000000000:oidc-provider/" + provider + "\"}, " + subject
                        + "\"Action\": \"sts:AssumeRoleWithWebIdentity\"");
        String open = scoped.replace(subject, "");
        assertNotEquals(scoped, open);

        String refused = "shared-provider-open-" + suffix;
        createStack(refused, open);
        assertStackStatus(refused, "ROLLBACK_COMPLETE");
        iam("GetRole", roleName).statusCode(404);

        String stackName = "shared-provider-" + suffix;
        createStack(stackName, scoped);
        assertStackStatus(stackName, "CREATE_COMPLETE");
        String stored = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Federated\":"
                + "\"arn:aws:iam::000000000000:oidc-provider/" + provider + "\"},"
                + "\"Action\":\"sts:AssumeRoleWithWebIdentity\"}]}";
        RequestScopes.runAs("000000000000", () -> iamService.restoreAssumeRolePolicy(roleName, stored));

        updateStack(stackName, scoped.replace("\"AssumeRolePolicyDocument\"",
                "\"MaxSessionDuration\": 7200, \"AssumeRolePolicyDocument\""));
        assertStackStatus(stackName, "UPDATE_COMPLETE");
        iam("GetRole", roleName).statusCode(200)
                .body(containsString("<MaxSessionDuration>7200</MaxSessionDuration>"))
                .body(not(containsString("repo")));
    }

    private static ValidatableResponse iam(String action, String roleName) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", action)
            .formParam("RoleName", roleName)
        .when()
            .post("/")
        .then();
    }

    @Test
    void updateStack_iamRoleTrustPolicyChangeIsApplied() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "trust-policy-update-" + suffix;
        String roleName = "trust-policy-role-" + suffix;

        createStack(stackName, stackWithTrustPolicy(roleName, "lambda.amazonaws.com"));
        assertStackStatus(stackName, "CREATE_COMPLETE");

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "GetRole")
            .formParam("RoleName", roleName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("lambda.amazonaws.com"));

        // Update: trust policy's principal changes from lambda to ec2 — the role already exists,
        // so this exercises the adoption path (EntityAlreadyExists) rather than a fresh create.
        updateStack(stackName, stackWithTrustPolicy(roleName, "ec2.amazonaws.com"));
        assertStackStatus(stackName, "UPDATE_COMPLETE");

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", IAM_AUTH)
            .formParam("Action", "GetRole")
            .formParam("RoleName", roleName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("ec2.amazonaws.com"))
            .body(not(containsString("lambda.amazonaws.com")));
    }
}
