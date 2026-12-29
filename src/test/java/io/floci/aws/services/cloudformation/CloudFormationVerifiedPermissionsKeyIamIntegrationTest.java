package io.floci.aws.services.cloudformation;

import io.floci.aws.services.verifiedpermissions.CedarSidecarClient;
import io.floci.aws.services.verifiedpermissions.VerifiedPermissionsKeyFixture;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.kms.KmsClient;

import static io.floci.aws.services.verifiedpermissions.VerifiedPermissionsKeyFixture.NEEDED;
import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The customer managed key of a stack's policy store is used as who the stack acts as: its service role, or the caller
 * of the operation without one.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationVerifiedPermissionsKeyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String OWN = allow("verifiedpermissions:*", "cognito-idp:*");
    private static final String DENIED = "Service or caller is not authorized to use the provided AWS KMS key";

    /** Takes the entity type of the identity source, which the Cedar container would read. */
    @InjectMock
    CedarSidecarClient cedar;

    private final String key = VerifiedPermissionsKeyFixture.createKey(account,
            VerifiedPermissionsKeyFixture.serviceStatement(account));

    // Catches: a stack that makes a policy store under a key neither its role nor its caller may use, or changes and
    // deletes what is in one without it.
    @Test
    void aStacksPolicyStoreNeedsTheRightToUseItsKey() {
        createAs(caller(STACKS_ONLY, OWN, statement("Allow",
                NEEDED.stream().filter(action -> !action.equals("kms:Encrypt")).toList(), key)), template("first", ""),
                null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(reason(), containsString(DENIED));
        stores().body("policyStores", hasSize(0));
        deleteStack(root);

        createAs(root, template("first", ""), serviceRole(EnforcementFixtures.uniqueName("policies"),
                OWN + "," + statement("Allow", NEEDED, key)));
        assertEquals("CREATE_COMPLETE", terminal());
        deleteStack(root);

        deploy("CreateStack", root, template("first", ""), "CREATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, OWN), template("second", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(reason(), containsString(DENIED));
        stores().body("policyStores[0].description", equalTo("first"));
        deploy("UpdateStack", caller(STACKS_ONLY, OWN, statement("Allow", "kms:Decrypt", key)), template("second", ""),
                "UPDATE_COMPLETE");
        stores().body("policyStores[0].description", equalTo("second"));

        cfn("DeleteStack", caller(STACKS_ONLY, OWN)).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        assertThat(stackEvents(), containsString(DENIED));
        deleteStack(caller(STACKS_ONLY, OWN, statement("Allow", "kms:Decrypt", key)));
        stores().body("policyStores", hasSize(0));
    }

    // Catches: an update decided on the right of its caller where the service role the stack acts as has none to the key.
    @Test
    void anUpdateAsAServiceRoleNeedsTheRolesRightToThePolicyStoresKey() {
        deploy("CreateStack", root, template("first", ""), "CREATE_COMPLETE");
        updateAs(serviceRole(EnforcementFixtures.uniqueName("policies"), OWN), template("second", ""),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(reason(), containsString(DENIED));
        stores().body("policyStores[0].description", equalTo("first"));

        updateAs(serviceRole(EnforcementFixtures.uniqueName("policies"),
                OWN + "," + statement("Allow", "kms:Decrypt", key)), template("second", ""), "UPDATE_COMPLETE");
        stores().body("policyStores[0].description", equalTo("second"));
        deleteStack(root);
    }

    // Catches: a rollback that leaves the update in place where the key is no longer enabled by then.
    @Test
    void aRollbackPutsThePolicyStoreBackUnasked() {
        deploy("CreateStack", root, template("first", ""), "CREATE_COMPLETE");
        deploy("UpdateStack", root, template("second", failingResourceAfter("Store")), "UPDATE_ROLLBACK_COMPLETE");
        stores().body("policyStores[0].description", equalTo("first"));
        try (KmsClient kms = VerifiedPermissionsKeyFixture.kms(account)) {
            kms.disableKey(disable -> disable.keyId(key));
            deploy("UpdateStack", root, template("second", ""), "UPDATE_ROLLBACK_COMPLETE");
            assertThat(reason(), containsString("Configured AWS KMS key does not have a valid configuration"));
            stores().body("policyStores[0].description", equalTo("first"));
            kms.enableKey(enable -> enable.keyId(key));
        }
        deleteStack(root);
    }

    private String reason() {
        return CfnStackWaits.failedResourceReason(stack, root.get("Authorization"));
    }

    private ValidatableResponse stores() {
        return VerifiedPermissionsKeyFixture
                .call(port(), auth(account, "verifiedpermissions"), "ListPolicyStores", "{}")
                .statusCode(200);
    }

    private String template(String description, String more) {
        return """
                {"Resources": {
                  "Store": {"Type": "AWS::VerifiedPermissions::PolicyStore", "Properties": {"Description": "%s",
                    "ValidationSettings": {"Mode": "OFF"}, "EncryptionSettings": {"KmsEncryptionSettings": {
                      "Key": "%s", "EncryptionContext": {"policy_owner": "Tim"}}}}},
                  "Source": {"Type": "AWS::VerifiedPermissions::IdentitySource", "Properties": {
                    "PolicyStoreId": {"Ref": "Store"}, "Configuration": {"CognitoUserPoolConfiguration": {
                      "UserPoolArn": "arn:aws:cognito-idp:us-east-1:%s:userpool/us-east-1_example"}}}}%s}}"""
                .formatted(description, key, account, more);
    }
}
