package io.floci.aws.services.codedeploy;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.codedeploy.CodeDeployClient;
import software.amazon.awssdk.services.codedeploy.model.DeploymentGroupInfo;
import software.amazon.awssdk.services.iam.IamClient;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, a deployment group takes only a service role CodeDeploy can assume, through
 * the API and from a stack. A refused request leaves no group behind and changes none.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CodeDeployGroupRoleIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String CODEDEPLOY = "codedeploy.amazonaws.com";
    private static final String EC2 = "ec2.amazonaws.com";
    private static final String ALL_AT_ONCE = "CodeDeployDefault.AllAtOnce";
    private static final String ONE_AT_A_TIME = "CodeDeployDefault.OneAtATime";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private CodeDeployClient codeDeploy;
    private String application;

    @BeforeEach
    void createApplication() {
        codeDeploy = AwsTestClients.create(CodeDeployClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
        application = uniqueName("role-app");
        codeDeploy.createApplication(r -> r.applicationName(application));
    }

    @AfterEach
    void deleteApplication() {
        codeDeploy.deleteApplication(r -> r.applicationName(application));
        codeDeploy.close();
    }

    @Test
    void aRoleCodeDeployCannotAssumeIsRefusedAndNoGroupIsMade() {
        String missing = "arn:aws:iam::" + ACCOUNT + ":role/" + uniqueName("missing");
        for (String role : List.of(missing, role(EC2))) {
            assertRefused(role, () -> createGroup("group", role));
            assertAwsError("DeploymentGroupDoesNotExistException", 400, () -> group("group"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-a-role-arn", ""})
    void aValueThatIsNoArnIsRefusedAsOne(String role) {
        AwsServiceException error = assertAwsError("InvalidRoleException", 400, () -> createGroup("group", role));

        assertEquals("ARNs must start with 'arn:': " + role, error.awsErrorDetails().errorMessage());
        assertAwsError("DeploymentGroupDoesNotExistException", 400, () -> group("group"));
    }

    @ParameterizedTest
    @ValueSource(strings = {CODEDEPLOY, "codedeploy.us-east-1.amazonaws.com"})
    void aRoleThatTrustsCodeDeployIsAccepted(String principal) {
        String role = role(principal);

        createGroup("group", role);

        assertEquals(role, group("group").serviceRoleArn());
    }

    @Test
    void theRolesTrustPolicySeesTheDeploymentGroupsArn() {
        String role = roleWithTrust(trust(CODEDEPLOY, """
                ,"Condition":{"ArnLike":{"aws:SourceArn":
                "arn:aws:codedeploy:us-east-1:%s:deploymentgroup:%s/blue*"}}""".formatted(ACCOUNT, application)));

        assertRefused(role, () -> createGroup("green", role));
        createGroup("blue", role);

        assertRefused(role, () -> codeDeploy.updateDeploymentGroup(r -> r.applicationName(application)
                .currentDeploymentGroupName("blue").newDeploymentGroupName("green").serviceRoleArn(role)));
        codeDeploy.updateDeploymentGroup(r -> r.applicationName(application)
                .currentDeploymentGroupName("blue").newDeploymentGroupName("blue-2").serviceRoleArn(role));
        assertEquals(role, group("blue-2").serviceRoleArn());
    }

    @Test
    void anUpdateToARoleCodeDeployCannotAssumeChangesNothing() {
        String role = role(CODEDEPLOY);
        String other = role(EC2);
        createGroup("group", role);

        assertRefused(other, () -> codeDeploy.updateDeploymentGroup(r -> r.applicationName(application)
                .currentDeploymentGroupName("group").serviceRoleArn(other).deploymentConfigName(ALL_AT_ONCE)));

        assertEquals(role, group("group").serviceRoleArn());
        assertEquals(ONE_AT_A_TIME, group("group").deploymentConfigName());
    }

    @Test
    void anUpdateThatNamesNoRoleIsNotChecked() {
        String role = role(CODEDEPLOY);
        createGroup("group", role);
        changeTrust(role, EC2);

        codeDeploy.updateDeploymentGroup(r -> r.applicationName(application)
                .currentDeploymentGroupName("group").deploymentConfigName(ALL_AT_ONCE));

        assertEquals(ALL_AT_ONCE, group("group").deploymentConfigName());
    }

    @Test
    void aStackWhoseGroupNamesSuchARoleRollsBack() {
        String role = role(EC2);
        String stack = uniqueName("codedeploy-role");
        try (CloudFormationClient cloudFormation = cloudFormation()) {
            cleanUpStack(stack);
            CfnStackWaits.createStack(cloudFormation, stack, groupTemplate(role), "ROLLBACK_COMPLETE");
        }

        assertReason(role, stack);
        assertAwsError("DeploymentGroupDoesNotExistException", 400, () -> group("group"));
    }

    @Test
    void aStackUpdateToSuchARoleRollsBackToTheOldOne() {
        String role = role(CODEDEPLOY);
        String other = role(EC2);
        String stack = uniqueName("codedeploy-role");
        try (CloudFormationClient cloudFormation = cloudFormation()) {
            cleanUpStack(stack);
            CfnStackWaits.createStack(cloudFormation, stack, groupTemplate(role), "CREATE_COMPLETE");
            CfnStackWaits.updateStack(cloudFormation, stack, groupTemplate(other), "UPDATE_ROLLBACK_COMPLETE");
        }

        assertReason(other, stack);
        assertEquals(role, group("group").serviceRoleArn());
    }

    /** A rollback restores what the stack had, so it does not check the previous role again. */
    @Test
    void aStackRollbackPutsThePreviousRoleBackThoughItNoLongerTrustsCodeDeploy() {
        String role = role(CODEDEPLOY);
        String other = role(CODEDEPLOY);
        String stack = uniqueName("codedeploy-role");
        try (CloudFormationClient cloudFormation = cloudFormation()) {
            cleanUpStack(stack);
            CfnStackWaits.createStack(cloudFormation, stack, groupTemplate(role), "CREATE_COMPLETE");
            changeTrust(role, EC2);
            CfnStackWaits.updateStack(cloudFormation, stack,
                    groupTemplate(other, CfnStackWaits.failingResourceAfter("Group")), "UPDATE_ROLLBACK_COMPLETE");
        }

        assertEquals(role, group("group").serviceRoleArn());
    }

    /** CloudFormation makes no call for a group whose properties stay as they are. */
    @Test
    void aStackUpdateChecksTheRoleOnlyOfAGroupItChanges() {
        String role = role(CODEDEPLOY);
        String stack = uniqueName("codedeploy-role");
        String template = groupTemplate(role);
        String withMetadata = template.replace("\"Properties\"", "\"Metadata\": {\"Note\": \"new\"}, \"Properties\"");
        String withConfig = template.replace("\"DeploymentGroupName\"",
                "\"DeploymentConfigName\": \"" + ALL_AT_ONCE + "\", \"DeploymentGroupName\"");
        try (CloudFormationClient cloudFormation = cloudFormation()) {
            cleanUpStack(stack);
            CfnStackWaits.createStack(cloudFormation, stack, template, "CREATE_COMPLETE");
            changeTrust(role, EC2);
            CfnStackWaits.updateStack(cloudFormation, stack, withMetadata, "UPDATE_COMPLETE");
            CfnStackWaits.updateStack(cloudFormation, stack, withConfig, "UPDATE_ROLLBACK_COMPLETE");
        }

        assertReason(role, stack);
        assertEquals(ONE_AT_A_TIME, group("group").deploymentConfigName());
    }

    private String groupTemplate(String role) {
        return groupTemplate(role, "");
    }

    private String groupTemplate(String role, String otherResources) {
        return """
                {"Resources": {"Group": {"Type": "AWS::CodeDeploy::DeploymentGroup", "Properties": {
                  "ApplicationName": "%s", "DeploymentGroupName": "group", "ServiceRoleArn": "%s"}}%s}}
                """.formatted(application, role, otherResources);
    }

    private void createGroup(String name, String role) {
        codeDeploy.createDeploymentGroup(r -> r.applicationName(application).deploymentGroupName(name)
                .serviceRoleArn(role));
    }

    private DeploymentGroupInfo group(String name) {
        return codeDeploy.getDeploymentGroup(r -> r.applicationName(application).deploymentGroupName(name))
                .deploymentGroupInfo();
    }

    private String role(String principal) {
        return roleWithTrust(trust(principal, ""));
    }

    private String roleWithTrust(String trustPolicy) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", uniqueName("codedeploy"),
                trustPolicy, EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "ec2:*", "*")));
    }

    private void changeTrust(String role, String principal) {
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.AWS_GLOBAL, endpoint)) {
            iam.updateAssumeRolePolicy(r -> r.roleName(role.substring(role.lastIndexOf('/') + 1))
                    .policyDocument(trust(principal, "")));
        }
    }

    private static String trust(String principal, String condition) {
        return EnforcementFixtures.policyOf("""
                {"Effect":"Allow","Principal":{"Service":"%s"},"Action":"sts:AssumeRole"%s}"""
                .formatted(principal, condition));
    }

    private CloudFormationClient cloudFormation() {
        return AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
    }

    private void cleanUpStack(String stack) {
        cleanup.register(() -> {
            try (CloudFormationClient cloudFormation = cloudFormation()) {
                CfnStackWaits.deleteStack(cloudFormation, stack);
            }
        });
    }

    private void assertReason(String role, String stack) {
        String reason = CfnStackWaits.failedResourceReason(stack, EnforcementFixtures.auth(ACCOUNT, "cloudformation"));
        assertTrue(reason.contains(refusal(role)), reason);
    }

    private static void assertRefused(String role, Executable call) {
        AwsServiceException error = assertAwsError("InvalidRoleException", 400, call);
        assertEquals(refusal(role), error.awsErrorDetails().errorMessage());
    }

    private static String refusal(String role) {
        return "AWS CodeDeploy does not have the permissions required to assume the role " + role + ".";
    }
}
