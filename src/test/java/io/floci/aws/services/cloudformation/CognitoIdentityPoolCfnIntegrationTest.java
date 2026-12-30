package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** An identity pool and the claims it maps to session tags through a stack, read back over the Cognito API. */
@QuarkusTest
class CognitoIdentityPoolCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-identity-pool");

    @Test
    void aPoolAndItsClaimsChangeInPlaceAndClaimsMoveToAnotherProvider() {
        Stack created = stack.create(template("old", "a.example", ""));
        String pool = output(created, "Pool");
        assertEquals(pool, output(created, "PoolId"));
        assertEquals(pool + "|a.example", output(created, "Claims"));
        assertPool(pool, "old").body("IdentityPoolName", equalTo(output(created, "PoolName")))
                .body("IdentityPoolName", matchesPattern("Pool_[0-9a-zA-Z]{12}"));
        claims(pool, "a.example").body("PrincipalTags", equalTo(Map.of("old", "sub")));

        stack.update(template("new", "a.example", CfnStackWaits.failingResourceAfter("Claims")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertPool(pool, "old");
        claims(pool, "a.example").body("PrincipalTags", equalTo(Map.of("old", "sub")));

        Stack changed = stack.update(template("new", "a.example", ""), "UPDATE_COMPLETE");
        assertEquals(created.outputs(), changed.outputs());
        assertPool(pool, "new");
        claims(pool, "a.example").body("PrincipalTags", equalTo(Map.of("new", "sub")));

        Stack moved = stack.update(template("new", "b.example", ""), "UPDATE_COMPLETE");
        assertEquals(pool + "|b.example", output(moved, "Claims"));
        claims(pool, "a.example").body("PrincipalTags", anEmptyMap());
        claims(pool, "b.example").body("PrincipalTags", equalTo(Map.of("new", "sub")));

        CfnStackWaits.deleteStack(stack.name());
        identity("DescribeIdentityPool", "{\"IdentityPoolId\":\"" + pool + "\"}").statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    private static ValidatableResponse assertPool(String pool, String stage) {
        return identity("DescribeIdentityPool", "{\"IdentityPoolId\":\"" + pool + "\"}").statusCode(200)
                .body("AllowClassicFlow", equalTo("old".equals(stage)))
                .body("DeveloperProviderName", equalTo("login.example"))
                .body("IdentityPoolTags.stage", equalTo(stage));
    }

    private static ValidatableResponse claims(String pool, String provider) {
        return identity("GetPrincipalTagAttributeMap", "{\"IdentityPoolId\":\"" + pool
                + "\",\"IdentityProviderName\":\"" + provider + "\"}").statusCode(200);
    }

    private static ValidatableResponse identity(String operation, String body) {
        return given().header("X-Amz-Target", "AWSCognitoIdentityService." + operation)
                .contentType("application/x-amz-json-1.1").body(body).when().post("/").then();
    }

    private static String template(String stage, String provider, String more) {
        return """
                {"Resources": {
                  "Pool": {"Type": "AWS::Cognito::IdentityPool", "Properties": {
                    "AllowUnauthenticatedIdentities": true, "AllowClassicFlow": %2$s,
                    "DeveloperProviderName": "login.example",
                    "IdentityPoolTags": [{"Key": "stage", "Value": "%1$s"}]}},
                  "Claims": {"Type": "AWS::Cognito::IdentityPoolPrincipalTag", "Properties": {
                    "IdentityPoolId": {"Ref": "Pool"}, "IdentityProviderName": "%3$s",
                    "PrincipalTags": {"%1$s": "sub"}}}%4$s},
                 "Outputs": {"Pool": {"Value": {"Ref": "Pool"}},
                   "PoolId": {"Value": {"Fn::GetAtt": ["Pool", "Id"]}},
                   "PoolName": {"Value": {"Fn::GetAtt": ["Pool", "Name"]}},
                   "Claims": {"Value": {"Ref": "Claims"}}}}"""
                .formatted(stage, "old".equals(stage), provider, more);
    }
}
