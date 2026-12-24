package io.floci.aws.services.lakeformation;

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

/** With IAM enforcement on, a stack registers a location only with a role that its caller may pass. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class LakeFormationCloudFormationIamIntegrationTest {

    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/lake";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void theRoleOfALocationNeedsPassRole() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String anything = statement("Allow", "*", "*");
            allow(iam, user, anything + "," + statement("Deny", "iam:PassRole", ROLE));
            String stack = uniqueName("lake-");
            CfnStackWaits.createStack(caller, stack, location(stack, ROLE), "ROLLBACK_COMPLETE");
            assertReason(stack);
            CfnStackWaits.deleteStack(caller, stack);

            CfnStackWaits.createStack(caller, stack, location(stack, ROLE + "-first"), "CREATE_COMPLETE");
            CfnStackWaits.updateStack(caller, stack, location(stack, ROLE), "UPDATE_ROLLBACK_COMPLETE");
            assertReason(stack);

            // The role may be passed, but to no other service.
            allow(iam, user, anything + """
                    , {"Effect": "Deny", "Action": "iam:PassRole", "Resource": "*", "Condition": {
                      "StringNotEquals": {"iam:PassedToService": "lakeformation.amazonaws.com"}}}""");
            CfnStackWaits.updateStack(caller, stack, location(stack, ROLE), "UPDATE_COMPLETE");
            CfnStackWaits.deleteStack(caller, stack);
        }
    }

    private static String location(String bucket, String role) {
        return """
                {"Resources": {"Location": {"Type": "AWS::LakeFormation::Resource", "Properties": {
                  "ResourceArn": "arn:aws:s3:::%s", "UseServiceLinkedRole": false, "RoleArn": "%s"}}}}"""
                .formatted(bucket, role);
    }

    private static void allow(String iam, String user, String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, iam, user, "stacks", policyOf(statements));
    }

    private static void assertReason(String stack) {
        assertThat(CfnStackWaits.failedResourceReason(stack, auth(ACCOUNT, "cloudformation")),
                containsString("iam:PassRole"));
    }
}
