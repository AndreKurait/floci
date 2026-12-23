package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.empty;

/** Who deploys a stack makes a policy store take a user pool's tokens only as far as they may ask the store for it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationIdentitySourceEnforcementIntegrationTest extends CloudFormationEnforcementFixture {

    @Test
    void aCallerWhoMayNotAddAnIdentitySourceToTheStoreAddsNone() {
        String store = avp("CreatePolicyStore", "{\"validationSettings\":{\"mode\":\"OFF\"}}").statusCode(200)
                .extract().path("policyStoreId");
        String other = statement("Allow", "verifiedpermissions:CreateIdentitySource",
                "arn:aws:verifiedpermissions::" + account + ":policy-store/PSother");

        assertCreateRefused(caller(STACKS_ONLY, other), resource("AWS::VerifiedPermissions::IdentitySource",
                "\"PolicyStoreId\":\"" + store + "\",\"Configuration\":{\"CognitoUserPoolConfiguration\":{"
                        + "\"UserPoolArn\":\"arn:aws:cognito-idp:us-east-1:" + account + ":userpool/us-east-1_Example\"}}"),
                "verifiedpermissions:CreateIdentitySource", store);

        avp("ListIdentitySources", "{\"policyStoreId\":\"" + store + "\"}").statusCode(200)
                .body("identitySources", empty());
        avp("DeletePolicyStore", "{\"policyStoreId\":\"" + store + "\"}").statusCode(200);
    }

    private ValidatableResponse avp(String operation, String body) {
        return given().port(port()).header("Authorization", auth(account, "verifiedpermissions"))
                .header("X-Amz-Target", "VerifiedPermissions." + operation)
                .contentType("application/x-amz-json-1.0").body(body).post("/").then();
    }
}
