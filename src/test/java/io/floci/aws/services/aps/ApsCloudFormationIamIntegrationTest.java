package io.floci.aws.services.aps;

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
import software.amazon.awssdk.services.amp.AmpClient;
import software.amazon.awssdk.services.amp.model.ResourceNotFoundException;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** With IAM enforcement on, a stack asks who runs it for what the workspace's key, logs and policy need directly. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class ApsCloudFormationIamIntegrationTest {

    private static final String POLICY = """
            , "Policy": {"Type": "AWS::APS::ResourcePolicy", "Properties": {"WorkspaceArn": {"Ref": "Workspace"},
              "PolicyDocument": "{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[{\\"Effect\\":\\"Allow\\",\
            \\"Principal\\":{\\"AWS\\":\\"111122223333\\"},\\"Action\\":\\"aps:QueryMetrics\\",\
            \\"Resource\\":\\"*\\"}]}"}}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aWorkspacesKeyLogsAndPolicyNeedTheRightsOfTheDirectCalls() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (AmpClient amp = AwsTestClients.create(AmpClient.builder(), ACCOUNT, Region.US_EAST_1);
                KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient owner =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                        credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String key = kms.createKey(request -> request.description(user)).keyMetadata().arn();
            String keyed = workspace(user, "\"KmsKeyArn\": \"" + key + "\"", "");
            allowAllBut(iam, user, "kms:CreateGrant");
            assertRefused(owner, caller, keyed, "kms:CreateGrant");
            assertEquals(List.of(), amp.listWorkspaces(request -> request.alias(user)).workspaces());
            assertEquals(List.of(), kms.listGrants(request -> request.keyId(key)).grants());

            String logs = "\"LoggingConfiguration\": {\"LogGroupArn\": {\"Fn::GetAtt\": [\"%s\", \"Arn\"]}}";
            allowAllBut(iam, user, "logs:CreateLogDelivery");
            assertRefused(owner, caller, workspace(user, logs.formatted("A"), ""), "logs:CreateLogDelivery");
            assertEquals(List.of(), amp.listWorkspaces(request -> request.alias(user)).workspaces());

            allowAllBut(iam, user, "aps:PutResourcePolicy");
            assertRefused(owner, caller, workspace(user, logs.formatted("A"), POLICY), "aps:PutResourcePolicy");

            allowAllBut(iam, user, "ec2:RunInstances");
            String stack = uniqueName("aps-");
            String all = "\"KmsKeyArn\": \"" + key + "\", " + logs.formatted("A");
            CfnStackWaits.createStack(caller, stack, workspace(user, all, POLICY), "CREATE_COMPLETE");
            String id = amp.listWorkspaces(request -> request.alias(user)).workspaces().getFirst().workspaceId();
            assertFalse(kms.listGrants(request -> request.keyId(key)).grants().isEmpty());
            String first = logGroup(amp, id);

            allowAllBut(iam, user, "logs:UpdateLogDelivery");
            CfnStackWaits.updateStack(caller, stack, workspace(user, all.replace("\"A\"", "\"B\""), POLICY),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertReason(stack, "logs:UpdateLogDelivery");
            assertEquals(first, logGroup(amp, id));
            allowAllBut(iam, user, "logs:DeleteLogDelivery");
            CfnStackWaits.updateStack(caller, stack, workspace(user, "\"KmsKeyArn\": \"" + key + "\"", POLICY),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertReason(stack, "logs:DeleteLogDelivery");
            assertEquals(first, logGroup(amp, id));

            allowAllBut(iam, user, "aps:DeleteResourcePolicy");
            caller.deleteStack(request -> request.stackName(stack));
            CfnStackWaits.awaitStatus(owner, stack, "DELETE_FAILED");
            assertThat(owner.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                    .filter(event -> "DELETE_FAILED".equals(event.resourceStatusAsString()))
                    .map(StackEvent::resourceStatusReason).toList().toString(),
                    containsString("aps:DeleteResourcePolicy"));
            allowAllBut(iam, user, "ec2:RunInstances");
            CfnStackWaits.deleteStack(caller, stack);
            assertThrows(ResourceNotFoundException.class,
                    () -> amp.describeWorkspace(request -> request.workspaceId(id)));
        }
    }

    private static String workspace(String alias, String properties, String more) {
        return """
                {"Resources": {"A": {"Type": "AWS::Logs::LogGroup"}, "B": {"Type": "AWS::Logs::LogGroup"},
                  "Workspace": {"Type": "AWS::APS::Workspace", "Properties": {"Alias": "%s", %s}}%s}}"""
                .formatted(alias, properties, more);
    }

    private static String logGroup(AmpClient amp, String id) {
        return amp.describeLoggingConfiguration(request -> request.workspaceId(id)).loggingConfiguration()
                .logGroupArn();
    }

    private static void allowAllBut(String iam, String user, String denied) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, iam, user, "stacks",
                policyOf(statement("Allow", "*", "*") + "," + statement("Deny", denied, "*")));
    }

    private static void assertRefused(CloudFormationClient owner, CloudFormationClient caller, String template,
                                      String action) {
        String stack = uniqueName("refused-");
        CfnStackWaits.createStack(caller, stack, template, "ROLLBACK_COMPLETE");
        assertReason(stack, action);
        CfnStackWaits.deleteStack(owner, stack);
    }

    private static void assertReason(String stack, String action) {
        assertThat(CfnStackWaits.failedResourceReason(stack, auth(ACCOUNT, "cloudformation")),
                containsString(action));
    }
}
