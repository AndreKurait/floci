package io.floci.aws.services.memorydb;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** With IAM enforcement on, a stack puts only those users into an ACL that its caller may. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class MemoryDbCloudFormationIamIntegrationTest {

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aUserPutIntoAnAclNeedsTheRightToUseIt() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            EnforcementFixtures.putUserPolicy(RestAssured.port, iam, user, "stacks", policyOf(
                    statement("Allow", "*", "*") + "," + statement("Deny", "memorydb:*Acl",
                            "arn:aws:memorydb:*:*:user/*-admin")));
            String stack = uniqueName("memorydb-");
            CfnStackWaits.createStack(caller, stack, users(stack, "Admin"), "ROLLBACK_COMPLETE");
            assertReason(stack, "memorydb:CreateAcl");
            CfnStackWaits.deleteStack(caller, stack);

            CfnStackWaits.createStack(caller, stack, users(stack, "Reader"), "CREATE_COMPLETE");
            CfnStackWaits.updateStack(caller, stack, users(stack, "Admin"), "UPDATE_ROLLBACK_COMPLETE");
            assertReason(stack, "memorydb:UpdateAcl");
            CfnStackWaits.updateStack(caller, stack, users(stack, "Writer"), "UPDATE_COMPLETE");
            CfnStackWaits.deleteStack(caller, stack);
        }
    }

    private static String users(String name, String member) {
        return """
                {"Resources": {
                  "Admin": {"Type": "AWS::MemoryDB::User", "Properties": {"UserName": "%1$s-admin",
                    "AccessString": "on ~* +@all", "AuthenticationMode": {"Type": "iam"}}},
                  "Reader": {"Type": "AWS::MemoryDB::User", "Properties": {"UserName": "%1$s-reader",
                    "AccessString": "on ~* +@read", "AuthenticationMode": {"Type": "iam"}}},
                  "Writer": {"Type": "AWS::MemoryDB::User", "Properties": {"UserName": "%1$s-writer",
                    "AccessString": "on ~* +@write", "AuthenticationMode": {"Type": "iam"}}},
                  "Members": {"Type": "AWS::MemoryDB::ACL", "Properties": {"ACLName": "%1$s",
                    "UserNames": [{"Ref": "%2$s"}]}}}}""".formatted(name, member);
    }

    private static void assertReason(String stack, String action) {
        assertThat(CfnStackWaits.failedResourceReason(stack, auth(ACCOUNT, "cloudformation")),
                containsString(action));
    }
}
