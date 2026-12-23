package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;

/**
 * A stack's {@code AWS::Cognito::IdentityPool} gives its guests the role of the stack's
 * {@code AWS::Cognito::IdentityPoolRoleAttachment}, which who deploys the stack must be allowed to pass and to set.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationIdentityPoolIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String POOL_ONLY = allow("cognito-identity:CreateIdentityPool",
            "cognito-identity:DeleteIdentityPool");
    private static final String GUESTS_TRUST = "{\"Statement\":{\"Effect\":\"Allow\",\"Principal\":{\"Federated\":"
            + "\"cognito-identity.amazonaws.com\"},\"Action\":\"sts:AssumeRoleWithWebIdentity\"}}";
    private static final String SET_ROLES = allow("cognito-identity:SetIdentityPoolRoles");

    @Test
    void theGuestsOfAStacksPoolGetItsRole() {
        String role = guestRole();
        Map<String, String> caller = caller(STACKS_ONLY, POOL_ONLY, SET_ROLES, pass(role));

        deploy("CreateStack", caller, template(role), "CREATE_COMPLETE");
        String pool = CfnRequests.output(CfnRequests.describe(stack, root.get("Authorization")), "PoolId");
        identities("GetIdentityPoolRoles", "{\"IdentityPoolId\":\"" + pool + "\"}").statusCode(200)
                .body("Roles.unauthenticated", equalTo(role));
        String identity = guest("GetId", "{\"IdentityPoolId\":\"" + pool + "\"}").statusCode(200)
                .extract().path("IdentityId");
        guest("GetCredentialsForIdentity", "{\"IdentityId\":\"" + identity + "\"}").statusCode(200)
                .body("Credentials.AccessKeyId", startsWith("ASIA"));

        deleteStack(caller);
        guest("GetId", "{\"IdentityPoolId\":\"" + pool + "\"}").statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    /** The template of the pool's roles stays the same; the role they name is another resource's value. */
    @Test
    void aRoleChangedAtItsSourceIsTheOneTheGuestsGet() {
        String template = template("%s").replace("\"%s\"", "{\"Fn::GetAtt\":[\"Source\",\"Value\"]}");
        String role = guestRole();
        String other = EnforcementFixtures.createRole(cleanup, port(), account, "/", "other-" + suffix, GUESTS_TRUST,
                policyOf(allow("s3:ListAllMyBuckets")));
        deploy("CreateStack", root, withSource(template, role), "CREATE_COMPLETE");
        String pool = CfnRequests.output(CfnRequests.describe(stack, root.get("Authorization")), "PoolId");

        deploy("UpdateStack", root, withSource(template, other), "UPDATE_COMPLETE");

        identities("GetIdentityPoolRoles", "{\"IdentityPoolId\":\"" + pool + "\"}").statusCode(200)
                .body("Roles.unauthenticated", equalTo(other));
    }

    /** As above, with the role an output of a nested stack. */
    @Test
    void aRoleChangedInANestedStackIsTheOneTheGuestsGet() {
        String role = guestRole();
        String other = EnforcementFixtures.createRole(cleanup, port(), account, "/", "other-" + suffix, GUESTS_TRUST,
                policyOf(allow("s3:ListAllMyBuckets")));
        String template = template("%s").replace("\"%s\"", "{\"Fn::GetAtt\":[\"Nested\",\"Outputs.Role\"]}")
                .replace("{\"Resources\":{", "{\"Resources\":{\"Nested\":{\"Type\":"
                        + "\"AWS::CloudFormation::Stack\",\"Properties\":{\"TemplateURL\":"
                        + "\"http://localhost/nested-" + suffix + "/role.json\"}},");
        putInS3("", "").statusCode(200);
        nestedTemplate(role);
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        String pool = CfnRequests.output(CfnRequests.describe(stack, root.get("Authorization")), "PoolId");

        nestedTemplate(other);
        deploy("UpdateStack", root, template, "UPDATE_COMPLETE");

        identities("GetIdentityPoolRoles", "{\"IdentityPoolId\":\"" + pool + "\"}").statusCode(200)
                .body("Roles.unauthenticated", equalTo(other));
    }

    private void nestedTemplate(String role) {
        putInS3("/role.json", "{\"Resources\":{\"Kept\":{\"Type\":\"AWS::SSM::Parameter\",\"Properties\":{"
                + "\"Type\":\"String\",\"Value\":\"x\"}}},\"Outputs\":{\"Role\":{\"Value\":\""
                + role + "\"}}}").statusCode(200);
    }

    private ValidatableResponse putInS3(String key, String body) {
        return given().port(port()).header("Authorization", auth(account, "s3")).body(body)
                .put("/nested-" + suffix + key).then();
    }

    @Test
    void aCallerWhoMayNotPassTheRoleGivesItToNoGuests() {
        String role = guestRole();

        assertCreateRefused(caller(STACKS_ONLY, POOL_ONLY, SET_ROLES, pass(role + "-other")), template(role),
                "iam:PassRole", role);
    }

    @Test
    void aCallerWhoMayNotSetThePoolsRolesSetsNone() {
        String pool = identities("CreateIdentityPool", "{\"IdentityPoolName\":\"own\","
                + "\"AllowUnauthenticatedIdentities\":true}").statusCode(200).extract().path("IdentityPoolId");
        String role = guestRole();

        assertCreateRefused(caller(STACKS_ONLY, POOL_ONLY, pass(role)), resource(
                "AWS::Cognito::IdentityPoolRoleAttachment", "\"IdentityPoolId\":\"" + pool
                        + "\",\"Roles\":{\"unauthenticated\":\"" + role + "\"}"),
                "cognito-identity:SetIdentityPoolRoles", "*");

        identities("GetIdentityPoolRoles", "{\"IdentityPoolId\":\"" + pool + "\"}").statusCode(200)
                .body("Roles", anEmptyMap());
    }

    @Test
    void aCallerWhoMayNotMakeAPoolMakesNone() {
        assertCreateRefused(caller(STACKS_ONLY, SET_ROLES), resource("AWS::Cognito::IdentityPool",
                "\"AllowUnauthenticatedIdentities\":true"), "cognito-identity:CreateIdentityPool", "*");
    }

    private static String pass(String role) {
        return statement("Allow", "iam:PassRole", role);
    }

    private String guestRole() {
        return EnforcementFixtures.createRole(cleanup, port(), account, "/", "guests-" + suffix,
                GUESTS_TRUST, policyOf(allow("s3:ListAllMyBuckets")));
    }

    private static String template(String role) {
        return """
                {"Resources":{
                  "Pool":{"Type":"AWS::Cognito::IdentityPool","Properties":{"AllowUnauthenticatedIdentities":true}},
                  "Roles":{"Type":"AWS::Cognito::IdentityPoolRoleAttachment","Properties":{
                    "IdentityPoolId":{"Ref":"Pool"},"Roles":{"unauthenticated":"%s"}}}},
                 "Outputs":{"PoolId":{"Value":{"Ref":"Roles"}}}}""".formatted(role);
    }

    private ValidatableResponse identities(String operation, String body) {
        return request(operation, body, Map.of("Authorization", auth(account, "cognito-identity")));
    }

    private ValidatableResponse guest(String operation, String body) {
        return request(operation, body, Map.of());
    }

    private ValidatableResponse request(String operation, String body, Map<String, String> headers) {
        return given().port(port()).headers(headers).header("X-Amz-Target", "AWSCognitoIdentityService." + operation)
                .contentType("application/x-amz-json-1.1").body(body).when().post("/").then();
    }
}
