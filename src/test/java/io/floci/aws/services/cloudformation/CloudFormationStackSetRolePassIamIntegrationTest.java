package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With IAM enforcement on, a stack passes the administration role of a stack set only where whoever runs it may. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationStackSetRolePassIamIntegrationTest {

    private static final String STACKS = statement("Allow", "cloudformation:*", "*");
    private static final String FIRST = "arn:aws:iam::" + ACCOUNT + ":role/first";
    private static final String SECOND = "arn:aws:iam::" + ACCOUNT + ":role/second";
    private static final String DEFAULT = "arn:aws:iam::" + ACCOUNT
            + ":role/AWSCloudFormationStackSetAdministrationRole";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("set-role-pass-");
    private CloudFormationClient root;
    private CloudFormationClient caller;
    private String user;

    @BeforeEach
    void setUp() {
        root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        user = uniqueName("cfn-");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        caller = AwsTestClients.create(CloudFormationClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
    }

    @AfterEach
    void tearDown() {
        CfnStackWaits.deleteStack(root, name);
        root.close();
        caller.close();
    }

    @Test
    void theCallerOfTheStackNeedsToPassTheAdministrationRoleOfAStackSet() {
        allow(STACKS + "," + pass(SECOND));
        caller.createStack(request -> request.stackName(name).templateBody(template(FIRST)));
        CfnStackWaits.awaitStatus(root, name, "ROLLBACK_COMPLETE");
        assertTrue(reasons().contains("iam:PassRole on resource: " + FIRST), reasons());
        CfnStackWaits.deleteStack(root, name);

        EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/", "first", """
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "sts:AssumeRole",
                  "Principal": {"Service": "cloudformation.amazonaws.com"}}]}""", policyOf(STACKS));
        allow(STACKS + "," + pass(FIRST));
        caller.createStack(request -> request.stackName(name).templateBody(template(FIRST)));
        CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
        assertEquals(FIRST, administrationRole());

        caller.updateStack(request -> request.stackName(name).templateBody(template(SECOND)));
        CfnStackWaits.awaitStatus(root, name, "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(reasons().contains("iam:PassRole on resource: " + SECOND), reasons());
        assertEquals(FIRST, administrationRole());
    }

    @Test
    void aSelfManagedStackSetThatNamesNoRoleIsPassedTheDefaultAdministrationRole() {
        allow(STACKS);
        caller.createStack(request -> request.stackName(name).templateBody(templateWithoutRole()));
        CfnStackWaits.awaitStatus(root, name, "ROLLBACK_COMPLETE");
        assertTrue(reasons().contains("iam:PassRole on resource: " + DEFAULT), reasons());
        CfnStackWaits.deleteStack(root, name);

        allow(STACKS + "," + pass(DEFAULT));
        caller.createStack(request -> request.stackName(name).templateBody(templateWithoutRole()));
        CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
    }

    private String administrationRole() {
        return root.describeStackSet(request -> request.stackSetName(name)).stackSet().administrationRoleARN();
    }

    private void allow(String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "stacks",
                policyOf(statements));
    }

    private static String pass(String role) {
        return """
                {"Effect": "Allow", "Action": "iam:PassRole", "Resource": "%s",
                 "Condition": {"StringEquals": {"iam:PassedToService": "cloudformation.amazonaws.com"}}}
                """.formatted(role);
    }

    private String template(String role) {
        return """
                {"Resources": {"Set": {"Type": "AWS::CloudFormation::StackSet", "Properties": {"StackSetName": "%s",
                 "PermissionModel": "SELF_MANAGED", "AdministrationRoleARN": "%s",
                 "TemplateBody": "{\\"Resources\\":{\\"Queue\\":{\\"Type\\":\\"AWS::SQS::Queue\\"}}}"}}}}
                """.formatted(name, role);
    }

    private String templateWithoutRole() {
        return """
                {"Resources": {"Set": {"Type": "AWS::CloudFormation::StackSet", "Properties": {"StackSetName": "%s",
                 "PermissionModel": "SELF_MANAGED",
                 "TemplateBody": "{\\"Resources\\":{\\"Queue\\":{\\"Type\\":\\"AWS::SQS::Queue\\"}}}"}}}}
                """.formatted(name);
    }

    private String reasons() {
        return root.describeStackEvents(request -> request.stackName(name)).stackEvents().stream()
                .map(event -> String.valueOf(event.resourceStatusReason())).collect(Collectors.joining("\n"));
    }
}
