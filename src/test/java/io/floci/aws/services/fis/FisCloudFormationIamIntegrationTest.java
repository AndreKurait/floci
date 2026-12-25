package io.floci.aws.services.fis;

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

/** With IAM enforcement on, a stack makes a template only of the actions that its caller may use. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class FisCloudFormationIamIntegrationTest {

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void eachActionOfATemplateNeedsTheRightToUseIt() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            EnforcementFixtures.putUserPolicy(RestAssured.port, iam, user, "stacks", policyOf(
                    statement("Allow", "*", "*") + "," + statement("Deny", "fis:*ExperimentTemplate",
                            "arn:aws:fis:*:*:action/aws:ec2:terminate-instances")));
            String stack = uniqueName("fis-");
            CfnStackWaits.createStack(caller, stack, template("terminate-instances"), "ROLLBACK_COMPLETE");
            assertReason(stack, "fis:CreateExperimentTemplate");
            CfnStackWaits.deleteStack(caller, stack);

            CfnStackWaits.createStack(caller, stack, template("stop-instances"), "CREATE_COMPLETE");
            CfnStackWaits.updateStack(caller, stack, template("terminate-instances"), "UPDATE_ROLLBACK_COMPLETE");
            assertReason(stack, "fis:UpdateExperimentTemplate");
            CfnStackWaits.updateStack(caller, stack, template("reboot-instances"), "UPDATE_COMPLETE");
            CfnStackWaits.deleteStack(caller, stack);
        }
    }

    @Test
    void aRollbackGivesBackAnActionOnlyForWhoMayUseIt() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (CloudFormationClient owner =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                        credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String all = statement("Allow", "*", "*") + "," + statement("Deny", "fis:UpdateExperimentTemplate",
                    "arn:aws:fis:*:*:action/aws:ec2:%s-instances");
            String stack = uniqueName("fis-");
            CfnStackWaits.createStack(owner, stack, template("terminate-instances"), "CREATE_COMPLETE");

            EnforcementFixtures.putUserPolicy(RestAssured.port, iam, user, "stacks",
                    policyOf(all.formatted("terminate")));
            String failing = template("stop-instances").replace("}}}}}}}",
                    "}}}}}" + CfnStackWaits.failingResourceAfter("Template") + "}}");
            CfnStackWaits.updateStack(caller, stack, failing, "UPDATE_ROLLBACK_FAILED");
            assertThat(owner.describeStackEvents(request -> request.stackName(stack)).toString(),
                    containsString("is not authorized to perform: fis:UpdateExperimentTemplate"));

            EnforcementFixtures.putUserPolicy(RestAssured.port, iam, user, "stacks", policyOf(all.formatted("stop")));
            caller.continueUpdateRollback(request -> request.stackName(stack));
            CfnStackWaits.awaitStatus(owner, stack, "UPDATE_ROLLBACK_COMPLETE");
            CfnStackWaits.deleteStack(owner, stack);
        }
    }

    @Test
    void whoMayUseSomeActionsAloneMakesAndChangesATemplateOfThem() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            EnforcementFixtures.putUserPolicy(RestAssured.port, iam, user, "stacks", policyOf(
                    statement("Allow", "cloudformation:*", "*") + "," + statement("Allow", "iam:PassRole", "*") + ","
                            + statement("Allow", "fis:*ExperimentTemplate", "arn:aws:fis:*:*:experiment-template/*")
                            + "," + statement("Allow", "fis:*ExperimentTemplate",
                            "arn:aws:fis:*:*:action/aws:ec2:stop-*") + "," + statement("Allow",
                            "fis:*ExperimentTemplate", "arn:aws:fis:*:*:action/aws:ec2:reboot-*")));
            String stack = uniqueName("fis-");
            CfnStackWaits.createStack(caller, stack, template("stop-instances"), "CREATE_COMPLETE");
            CfnStackWaits.updateStack(caller, stack, template("terminate-instances"), "UPDATE_ROLLBACK_COMPLETE");
            assertReason(stack, "fis:UpdateExperimentTemplate");
            CfnStackWaits.updateStack(caller, stack, template("reboot-instances"), "UPDATE_COMPLETE");
            CfnStackWaits.deleteStack(caller, stack);
        }
    }

    private static String template(String action) {
        return """
                {"Resources": {"Template": {"Type": "AWS::FIS::ExperimentTemplate", "Properties": {
                  "Description": "%1$s", "RoleArn": "arn:aws:iam::%2$s:role/fis",
                  "StopConditions": [{"Source": "none"}],
                  "Targets": {"Machines": {"ResourceType": "aws:ec2:instance", "ResourceTags": {"Env": "test"},
                    "SelectionMode": "ALL"}},
                  "Actions": {"Act": {"ActionId": "aws:ec2:%1$s", "Targets": {"Instances": "Machines"}}}}}}}"""
                .formatted(action, ACCOUNT);
    }

    private static void assertReason(String stack, String action) {
        assertThat(CfnStackWaits.failedResourceReason(stack, auth(ACCOUNT, "cloudformation")),
                containsString(action));
    }
}
