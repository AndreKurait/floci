package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The key of the custom sender triggers of a stack's user pool takes its grant from who the stack acts as: its service
 * role, or the caller of the operation without one.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationCognitoCustomSenderKeyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String OWN = allow("cognito-idp:*");
    private static final String REFUSED = "Encountered error when CreateGrant was attempted on the input KMS key";

    private final KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
    private final String key = kms.createKey().keyMetadata().arn();

    // Catches: a stack that has Cognito use a key neither its role nor its caller may use, or one asked for the key by
    // an update that leaves the triggers alone.
    @Test
    void aStacksUserPoolNeedsTheGrantOnItsCustomSendersKey() {
        createAs(caller(STACKS_ONLY, OWN), template("first", "first", ""), null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(reason(), containsString(REFUSED));
        assertEquals(List.of(), pools());
        deleteStack(root);

        String grant = statement("Allow", "kms:CreateGrant", key);
        createAs(root, template("first", "first", ""),
                serviceRole(EnforcementFixtures.uniqueName("pools"), OWN + "," + grant));
        assertEquals("CREATE_COMPLETE", terminal());
        assertEquals("first", sender());
        deleteStack(root);

        deploy("CreateStack", root, template("first", "first", ""), "CREATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, OWN), template("second", "first", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(reason(), containsString(REFUSED));
        assertEquals("first", sender());
        deploy("UpdateStack", caller(STACKS_ONLY, OWN), template("first", "second", ""), "UPDATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, OWN, grant), template("second", "second", ""), "UPDATE_COMPLETE");
        assertEquals("second", sender());
        deleteStack(caller(STACKS_ONLY, OWN));
        assertEquals(List.of(), pools());
    }

    // Catches: an update decided on the right of its caller where the service role the stack acts as may make no grant.
    @Test
    void anUpdateAsAServiceRoleNeedsTheRolesGrantOnTheCustomSendersKey() {
        deploy("CreateStack", root, template("first", "first", ""), "CREATE_COMPLETE");
        updateAs(serviceRole(EnforcementFixtures.uniqueName("pools"), OWN), template("second", "first", ""),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(reason(), containsString(REFUSED));
        assertEquals("first", sender());

        updateAs(serviceRole(EnforcementFixtures.uniqueName("pools"),
                OWN + "," + statement("Allow", "kms:CreateGrant", key)), template("second", "first", ""),
                "UPDATE_COMPLETE");
        assertEquals("second", sender());
        deleteStack(root);
    }

    // Catches: a rollback that leaves the update in place, or asks for a key that is no longer enabled by then.
    @Test
    void aRollbackPutsTheTriggersBackUnasked() {
        deploy("CreateStack", root, template("first", "first", ""), "CREATE_COMPLETE");
        deploy("UpdateStack", root, template("second", "first", failingResourceAfter("Pool")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("first", sender());
        kms.disableKey(disable -> disable.keyId(key));
        deploy("UpdateStack", root, template("second", "first", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(reason(), containsString(key + " is disabled."));
        assertEquals("first", sender());
        deleteStack(root);
    }

    private String reason() {
        return CfnStackWaits.failedResourceReason(stack, root.get("Authorization"));
    }

    private List<String> pools() {
        return cognito("ListUserPools", "{\"MaxResults\": 10}").extract().path("UserPools.Id");
    }

    /** The name of the function that sends the codes of the stack's user pool. */
    private String sender() {
        String function = cognito("DescribeUserPool", "{\"UserPoolId\": \"" + pools().getFirst() + "\"}")
                .body("UserPool.LambdaConfig.KMSKeyID", equalTo(key))
                .extract().path("UserPool.LambdaConfig.CustomEmailSender.LambdaArn");
        return function.substring(function.lastIndexOf(':') + 1);
    }

    private ValidatableResponse cognito(String action, String body) {
        return given().port(port()).header("Authorization", auth(account, "cognito-idp"))
                .contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService." + action).body(body).post("/").then()
                .statusCode(200);
    }

    private String template(String function, String tag, String more) {
        return """
                {"Resources": {
                  "Pool": {"Type": "AWS::Cognito::UserPool", "Properties": {"UserPoolName": "codes",
                    "UserPoolTags": {"step": "%s"}, "LambdaConfig": {"KMSKeyID": "%s", "CustomEmailSender": {
                      "LambdaVersion": "V1_0", "LambdaArn": "arn:aws:lambda:us-east-1:%s:function:%s"}}}}%s}}"""
                .formatted(tag, key, account, function, more);
    }
}
