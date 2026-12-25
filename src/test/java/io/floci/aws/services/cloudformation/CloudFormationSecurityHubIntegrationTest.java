package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.SecurityHubStacks.get;
import static io.floci.aws.services.cloudformation.SecurityHubStacks.post;
import static io.floci.aws.testing.CfnStackWaits.output;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The {@code AWS::SecurityHub} types, in an organization whose management account administers Security Hub. */
@QuarkusTest
class CloudFormationSecurityHubIntegrationTest {

    private static final String ACCOUNT = "940000000101";
    private static final String ARN = "arn:aws:securityhub:us-east-1:" + ACCOUNT + ":";
    private static final String STANDARD =
            "arn:aws:securityhub:us-east-1::standards/aws-foundational-security-best-practices/v/1.0.0";
    private static final String NAME = "cfn-securityhub";

    private CloudFormationClient stacks;

    @BeforeEach
    void connect() {
        stacks = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void disconnect() {
        stacks.close();
    }

    @Test
    void securityHubAndItsCentralConfigurationFollowTheTemplate() {
        Stack created = CfnStackWaits.createStack(stacks, NAME, template("one", ""), "CREATE_COMPLETE");
        assertEquals(ARN + "hub/default", output(created, "Hub"));
        assertEquals(ARN + "subscription/aws-foundational-security-best-practices/v/1.0.0",
                output(created, "Standard"));
        assertEquals(ACCOUNT + "/us-east-1", output(created, "Administrator"));
        assertEquals(ACCOUNT + "/us-east-1/securityhub-organization-configuration", output(created, "Configuration"));
        assertEquals("ROOT/" + output(created, "Root"), output(created, "Association"));
        assertEquals("SUCCESS", output(created, "AssociationStatus"));
        assertEquals(output(created, "First"), ARN + "configuration-policy/" + output(created, "FirstId"));
        assertState(created, "one");

        CfnStackWaits.updateStack(stacks, NAME,
                template("two", CfnStackWaits.failingResourceAfter("Association")), "UPDATE_ROLLBACK_COMPLETE");
        assertState(created, "one");
        Stack updated = CfnStackWaits.updateStack(stacks, NAME, template("two", ""), "UPDATE_COMPLETE");
        assertEquals(output(created, "Aggregator"), output(updated, "Aggregator"));
        assertState(updated, "two");

        assertRefused("Hub", "{\"Type\": \"AWS::SecurityHub::Hub\"}");
        assertRefused("Standard", "{\"Type\": \"AWS::SecurityHub::Standard\", \"Properties\": {\"StandardsArn\": \""
                + STANDARD + "\"}}");
        assertRefused("Administrator", "{\"Type\": \"AWS::SecurityHub::DelegatedAdmin\", \"Properties\": "
                + "{\"AdminAccountId\": \"" + ACCOUNT + "\"}}");
        assertRefused("Association", SecurityHubStacks.association('"' + output(updated, "Root") + '"',
                '"' + output(updated, "FirstId") + '"'));
        assertState(updated, "two");

        post(ACCOUNT, "/configurationPolicyAssociation/disassociate", "{\"ConfigurationPolicyIdentifier\": \""
                + output(updated, "SecondId") + "\", \"Target\": {\"RootId\": \"" + output(updated, "Root") + "\"}}");
        CfnStackWaits.updateStack(stacks, NAME, template("one", ""), "UPDATE_ROLLBACK_COMPLETE");

        CfnStackWaits.deleteStack(stacks, NAME);
        given().header("Authorization", auth(ACCOUNT, "securityhub")).get("/accounts").then().statusCode(404);
    }

    @Test
    void anAccountThatAdministersNoOrganizationKeepsNothingOfItsStack() {
        String account = "940000000103";
        try (CloudFormationClient other =
                AwsTestClients.create(CloudFormationClient.builder(), account, Region.US_EAST_1)) {
            CfnStackWaits.createStack(other, NAME, SecurityHubStacks.only("Hub", "{\"Type\": \"AWS::SecurityHub::Hub\"}"
                    + ", \"Configuration\": " + SecurityHubStacks.configuration("LOCAL", true)
                    .replace("\"Properties\"", "\"DependsOn\": \"Hub\", \"Properties\"")), "ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(NAME, auth(account, "cloudformation")),
                    containsString("Only the delegated Security Hub administrator account"));
            CfnStackWaits.deleteStack(other, NAME);
        }
    }

    private void assertRefused(String name, String resource) {
        String second = NAME + "-second";
        CfnStackWaits.createStack(stacks, second, SecurityHubStacks.only(name, resource), "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(second, auth(ACCOUNT, "cloudformation")),
                containsString("already exists"));
        CfnStackWaits.deleteStack(stacks, second);
    }

    private static void assertState(Stack stack, String stage) {
        boolean one = "one".equals(stage);
        JsonPath hub = get(ACCOUNT, "/accounts");
        assertEquals(!one, hub.getBoolean("AutoEnableControls"));
        assertEquals(one ? "STANDARD_CONTROL" : "SECURITY_CONTROL", hub.getString("ControlFindingGenerator"));
        assertEquals(Map.of("stage", stage), StackTags.others(get(ACCOUNT,
                "/tags/" + URLEncoder.encode(ARN + "hub/default", StandardCharsets.UTF_8)).getMap("Tags")));
        assertEquals(List.of(STANDARD), post(ACCOUNT, "/standards/get", "{}")
                .getList("StandardsSubscriptions.StandardsArn"));

        JsonPath aggregator = get(ACCOUNT, "/findingAggregator/get/" + output(stack, "Aggregator"));
        assertEquals(one ? "SPECIFIED_REGIONS" : "ALL_REGIONS", aggregator.getString("RegionLinkingMode"));
        assertEquals(one ? List.of("us-west-2") : null, aggregator.getList("Regions"));

        JsonPath configuration = get(ACCOUNT, "/organization/configuration");
        assertEquals(one ? "CENTRAL" : "LOCAL",
                configuration.getString("OrganizationConfiguration.ConfigurationType"));
        assertEquals("ENABLED", configuration.getString("OrganizationConfiguration.Status"));
        assertEquals(!one, configuration.getBoolean("AutoEnable"));

        JsonPath policy = get(ACCOUNT, "/configurationPolicy/get/" + output(stack, "FirstId"));
        assertEquals("policy-" + stage, policy.getString("Name"));
        assertEquals(!one, policy.getBoolean("ConfigurationPolicy.SecurityHub.ServiceEnabled"));
        if (one) {
            assertNull(policy.getString("Description"));
        } else {
            assertEquals("two", policy.getString("Description"));
        }
        JsonPath association = post(ACCOUNT, "/configurationPolicyAssociation/get",
                "{\"Target\": {\"RootId\": \"" + output(stack, "Root") + "\"}}");
        assertEquals(output(stack, one ? "FirstId" : "SecondId"), association.getString("ConfigurationPolicyId"));
        assertEquals("SUCCESS", association.getString("AssociationStatus"));
    }

    private static String template(String stage, String more) {
        boolean one = "one".equals(stage);
        String standards = "{\"SecurityHub\": {\"ServiceEnabled\": %s, \"EnabledStandardIdentifiers\": [\"" + STANDARD
                + "\"], \"SecurityControlsConfiguration\": {\"DisabledSecurityControlIdentifiers\": [\"IAM.1\"]}}}";
        String resources = """
                , %s,
                  "Standard": {"Type": "AWS::SecurityHub::Standard", "DependsOn": "Hub", "Properties": {
                    "StandardsArn": "%s"}},
                  "Aggregator": {"Type": "AWS::SecurityHub::FindingAggregator", "DependsOn": "Administrator",
                    "Properties": {%s}},
                  "First": {"Type": "AWS::SecurityHub::ConfigurationPolicy", "DependsOn": "Aggregator",
                    "Properties": {"Name": "policy-%s", %s "ConfigurationPolicy": %s}},
                  "Second": {"Type": "AWS::SecurityHub::ConfigurationPolicy", "DependsOn": "Aggregator",
                    "Properties": {"Name": "second", "ConfigurationPolicy": %s}},
                  "Configuration": %s,
                  "Association": %s%s""".formatted(SecurityHubStacks.administrator(ACCOUNT), STANDARD,
                one ? "\"RegionLinkingMode\": \"SPECIFIED_REGIONS\", \"Regions\": [\"us-west-2\"]"
                        : "\"RegionLinkingMode\": \"ALL_REGIONS\"",
                stage, one ? "" : "\"Description\": \"two\",", standards.formatted(!one), standards.formatted(true),
                SecurityHubStacks.configuration(one ? "CENTRAL" : "LOCAL", !one)
                        .replace("\"Properties\"", "\"DependsOn\": \"Aggregator\", \"Properties\""),
                SecurityHubStacks.association("{\"Fn::GetAtt\": [\"Organization\", \"RootId\"]}",
                        "{\"Fn::GetAtt\": [\"" + (one ? "First" : "Second") + "\", \"Id\"]}"), more);
        String outputs = """
                "Outputs": {
                   "Standard": {"Value": {"Ref": "Standard"}}, "Administrator": {"Value": {"Ref": "Administrator"}},
                   "Aggregator": {"Value": {"Ref": "Aggregator"}}, "First": {"Value": {"Ref": "First"}},
                   "FirstId": {"Value": {"Fn::GetAtt": ["First", "Id"]}},
                   "SecondId": {"Value": {"Fn::GetAtt": ["Second", "Id"]}},
                   "Configuration": {"Value": {"Ref": "Configuration"}},
                   "Association": {"Value": {"Ref": "Association"}},
                   "AssociationStatus": {"Value": {"Fn::GetAtt": ["Association", "AssociationStatus"]}},""";
        return SecurityHubStacks.organization("""
                , "AutoEnableControls": %s, "ControlFindingGenerator": "%s", "Tags": {"stage": "%s"}"""
                .formatted(!one, one ? "STANDARD_CONTROL" : "SECURITY_CONTROL", stage), resources)
                .replace("\"Outputs\": {", outputs);
    }
}
