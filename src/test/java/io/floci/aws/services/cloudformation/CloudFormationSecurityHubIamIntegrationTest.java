package io.floci.aws.services.cloudformation;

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
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;

import java.util.Arrays;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With IAM enforcement on, a stack changes Security Hub only for who may do so directly. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationSecurityHubIamIntegrationTest {

    private static final String ACCOUNT = "940000000102";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void whatActsOnOtherAccountsNeedsThePermissionOfTheDirectCall() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (CloudFormationClient owner =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                        credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String organization = uniqueName("organization-");
            Stack made = CfnStackWaits.createStack(owner, organization, SecurityHubStacks.organization("", ""),
                    "CREATE_COMPLETE");
            String root = '"' + output(made, "Root") + '"';
            String administrator = "{\"Resources\": {" + SecurityHubStacks.administrator(ACCOUNT)
                    .replace("\"DependsOn\": [\"Organization\", \"Hub\"],", "") + "}}";

            allow(iam, user, "securityhub:DisableOrganizationAdminAccount");
            assertRefused(owner, caller, administrator, "securityhub:EnableOrganizationAdminAccount");
            allow(iam, user, "securityhub:EnableOrganizationAdminAccount");
            String administrators = create(caller, administrator);

            allow(iam, user);
            String local = SecurityHubStacks.only("Settings", SecurityHubStacks.configuration("LOCAL", true));
            assertRefused(owner, caller, local, "securityhub:UpdateOrganizationConfiguration");
            String associated = SecurityHubStacks.only("Associated",
                    SecurityHubStacks.association(root, "\"SELF_MANAGED_SECURITY_HUB\""));
            assertRefused(owner, caller, associated, "securityhub:StartConfigurationPolicyAssociation");
            allow(iam, user, "securityhub:UpdateOrganizationConfiguration",
                    "securityhub:StartConfigurationPolicyAssociation");
            String settings = create(caller, local);
            String associations = create(caller, associated);

            allow(iam, user);
            assertKept(owner, caller, associations, "securityhub:StartConfigurationPolicyDisassociation");
            assertKept(owner, caller, settings, "securityhub:UpdateOrganizationConfiguration");
            assertKept(owner, caller, administrators, "securityhub:DisableOrganizationAdminAccount");
            allow(iam, user, "securityhub:StartConfigurationPolicyDisassociation",
                    "securityhub:UpdateOrganizationConfiguration", "securityhub:DisableOrganizationAdminAccount");
            for (String stack : new String[] {associations, settings, administrators}) {
                CfnStackWaits.deleteStack(caller, stack);
            }
            CfnStackWaits.deleteStack(owner, organization);
        }
    }

    @Test
    void aRuleIsMadeAndChangedOnlyByWhoMayDoSoDirectly() {
        String account = "555566668156";
        String iam = auth(account, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (CloudFormationClient owner =
                        AwsTestClients.create(CloudFormationClient.builder(), account, Region.US_EAST_1);
                CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                        credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String hub = uniqueName("hub-");
            CfnStackWaits.createStack(owner, hub, SecurityHubStacks.only("Hub",
                    "{\"Type\": \"AWS::SecurityHub::Hub\"}"), "CREATE_COMPLETE");

            allow(iam, user);
            assertRefused(owner, caller, rule("one"), "securityhub:CreateAutomationRule");
            allow(iam, user, "securityhub:CreateAutomationRule");
            String stack = create(caller, rule("one"));
            String arn = owner.describeStackResources(request -> request.stackName(stack)).stackResources().getFirst()
                    .physicalResourceId();

            CfnStackWaits.updateStack(caller, stack, rule("two"), "UPDATE_ROLLBACK_COMPLETE");
            assertReason(owner, stack, "securityhub:BatchUpdateAutomationRules");
            allowOn(iam, user, "securityhub:BatchUpdateAutomationRules", arn + "x");
            CfnStackWaits.updateStack(caller, stack, rule("two"), "UPDATE_ROLLBACK_COMPLETE");
            allowOn(iam, user, "securityhub:BatchUpdateAutomationRules", arn);
            CfnStackWaits.updateStack(caller, stack, rule("two"), "UPDATE_COMPLETE");

            assertKept(owner, caller, stack, "securityhub:BatchDeleteAutomationRules");
            allowOn(iam, user, "securityhub:BatchDeleteAutomationRules", arn);
            CfnStackWaits.deleteStack(caller, stack);
            CfnStackWaits.deleteStack(owner, hub);
        }
    }

    private static String rule(String description) {
        return SecurityHubStacks.only("Rule", """
                {"Type": "AWS::SecurityHub::AutomationRule", "Properties": {
                  "RuleName": "rule", "RuleOrder": 1, "Description": "%s",
                  "Criteria": {"Title": [{"Comparison": "EQUALS", "Value": "none"}]},
                  "Actions": [{"Type": "FINDING_FIELDS_UPDATE", "FindingFieldsUpdate": {"Confidence": 1}}]}}"""
                .formatted(description));
    }

    private static String create(CloudFormationClient caller, String template) {
        String stack = uniqueName("allowed-");
        CfnStackWaits.createStack(caller, stack, template, "CREATE_COMPLETE");
        return stack;
    }

    private static void assertRefused(CloudFormationClient owner, CloudFormationClient caller, String template,
                                      String action) {
        String stack = uniqueName("refused-");
        CfnStackWaits.createStack(caller, stack, template, "ROLLBACK_COMPLETE");
        assertReason(owner, stack, action);
        CfnStackWaits.deleteStack(owner, stack);
    }

    private static void assertKept(CloudFormationClient owner, CloudFormationClient caller, String stack,
                                   String action) {
        caller.deleteStack(request -> request.stackName(stack));
        CfnStackWaits.awaitStatus(owner, stack, "DELETE_FAILED");
        assertReason(owner, stack, action);
    }

    private static void allow(String iam, String user, String... actions) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, iam, user, "stacks",
                policyOf(Stream.concat(Stream.of("cloudformation:*"), Arrays.stream(actions))
                        .map(action -> statement("Allow", action, "*")).collect(Collectors.joining(","))));
    }

    private static void allowOn(String iam, String user, String action, String resource) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, iam, user, "stacks",
                policyOf(statement("Allow", "cloudformation:*", "*") + "," + statement("Allow", action, resource)));
    }

    private static void assertReason(CloudFormationClient stacks, String stack, String action) {
        String reasons = stacks.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .map(StackEvent::resourceStatusReason).filter(Objects::nonNull).collect(Collectors.joining("\n"));
        assertTrue(reasons.contains(action), reasons);
    }
}
