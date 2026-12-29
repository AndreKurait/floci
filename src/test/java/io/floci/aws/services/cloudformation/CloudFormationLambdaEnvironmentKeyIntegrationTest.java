package io.floci.aws.services.cloudformation;

import io.floci.aws.services.ses.model.Identity;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.deploy;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A stack sets or removes the customer managed key of a function's environment variables as whoever runs the stack
 * operation, and the key's permissions that Lambda asks of anyone who configures it ({@code kms:CreateGrant} and
 * {@code kms:Encrypt}, and {@code kms:Decrypt} to take the key from a function that keeps its variables) must allow
 * that identity.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationLambdaEnvironmentKeyIntegrationTest extends StackKeyCallerContract {

    private String role;

    CloudFormationLambdaEnvironmentKeyIntegrationTest() {
        super("lambda:*");
    }

    @ParameterizedTest
    @EnumSource(names = {"USER", "ROLE_SESSION"})
    void anIdentityDeniedDecryptIsRefusedTakingTheKeyFromAFunctionThatKeepsItsVariables(Identity identity) {
        String key = key();
        deploy("CreateStack", root, template(key), "CREATE_COMPLETE");
        send("UpdateStack", identity(identity, denied("kms:Decrypt", key)), template(null), null);
        assertRefused("UPDATE_ROLLBACK_COMPLETE", "kms:");
        assertMadeWith(key);
    }

    @Test
    void aUserAllowedTheKeyTakesItFromAFunctionThroughItsStack() {
        deploy("CreateStack", root, template(key()), "CREATE_COMPLETE");
        deploy("UpdateStack", caller(everything()), template(null), "UPDATE_COMPLETE");
        assertNull(function().statusCode(200).extract().path("KMSKeyArn"));
    }

    @Test
    void aUserDeniedTheKeyIsRefusedSettingItOnAFunctionOfItsStack() {
        String key = key();
        deploy("CreateStack", root, template(null), "CREATE_COMPLETE");
        send("UpdateStack", caller(denied("kms:*", key)), template(key), null);
        assertRefused("UPDATE_ROLLBACK_COMPLETE", "kms:");
        assertNull(function().statusCode(200).extract().path("KMSKeyArn"));
    }

    /** A function of {@code key}, if not null, keeping the same environment variables whatever the key. */
    @Override
    String template(String key) {
        if (role == null) {
            role = EnforcementFixtures.createLambdaRole(cleanup, port(), account);
        }
        return """
                {"Resources": {"Fn": {"Type": "AWS::Lambda::Function", "Properties": {
                  "FunctionName": "fn-%s", "Runtime": "nodejs22.x", "Handler": "index.handler", "Role": "%s",
                  "Code": {"ZipFile": "exports.handler = async () => 'ok';"}, %s
                  "Environment": {"Variables": {"SECRET": "value"}}}}}}
                """.formatted(suffix, role, key == null ? "" : "\"KmsKeyArn\": \"" + key + "\",");
    }

    @Override
    String refusal() {
        return "kms:";
    }

    @Override
    void assertNotMade(String key) {
        function().statusCode(404);
    }

    @Override
    void assertMadeWith(String key) {
        assertEquals(key, function().statusCode(200).extract().path("KMSKeyArn"));
    }

    private ValidatableResponse function() {
        return given().header("Authorization", auth(account, "lambda"))
                .get("/2015-03-31/functions/fn-" + suffix + "/configuration").then();
    }
}
