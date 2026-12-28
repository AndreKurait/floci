package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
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
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code AWS::SecurityHub::Insight}, {@code ::ActionTarget} and {@code ::AutomationRule}. */
@QuarkusTest
class CloudFormationSecurityHubResourcesIntegrationTest {

    private static final String ACCOUNT = "555566668155";
    private static final String NAME = "cfn-securityhub-resources";
    private static final String STATUS = "\"RuleStatus\": \"DISABLED\", \"IsTerminal\": true,";

    @Test
    void insightsActionsAndRulesFollowTheTemplate() {
        try (CloudFormationClient stacks =
                AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            Stack created = CfnStackWaits.createStack(stacks, NAME, template("one", STATUS, ""), "CREATE_COMPLETE");
            assertEquals("arn:aws:securityhub:us-east-1:" + ACCOUNT + ":action/custom/Escalate",
                    output(created, "Action"));
            assertEquals(output(created, "Rule"), output(created, "RuleArn"));
            assertEquals("arn:aws:iam::" + ACCOUNT + ":root", output(created, "RuleCreatedBy"));
            assertState(created, "one");

            CfnStackWaits.updateStack(stacks, NAME,
                    template("two", "", CfnStackWaits.failingResourceAfter("Rule")), "UPDATE_ROLLBACK_COMPLETE");
            assertState(created, "one");

            // The API has no way to take a rule's status away, so the rule stays disabled and terminal.
            Stack updated = CfnStackWaits.updateStack(stacks, NAME, template("two", "", ""), "UPDATE_COMPLETE");
            for (String output : List.of("Insight", "Action", "Rule", "RuleCreatedAt")) {
                assertEquals(output(created, output), output(updated, output));
            }
            assertState(updated, "two");

            String second = NAME + "-second";
            CfnStackWaits.createStack(stacks, second, SecurityHubStacks.only("Action", action("other")),
                    "ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(second, auth(ACCOUNT, "cloudformation")),
                    containsString("already exists"));
            CfnStackWaits.deleteStack(stacks, second);
            assertState(updated, "two");

            CfnStackWaits.updateStack(stacks, NAME, hub(""), "UPDATE_COMPLETE");
            assertEquals(List.of(), post(ACCOUNT, "/insights/get", "{}").getList("Insights"));
            assertEquals(List.of(), post(ACCOUNT, "/actionTargets/get", "{}").getList("ActionTargets"));
            assertEquals(List.of(), get(ACCOUNT, "/automationrules/list").getList("AutomationRulesMetadata"));
            CfnStackWaits.deleteStack(stacks, NAME);
        }
    }

    private static void assertState(Stack stack, String stage) {
        boolean one = "one".equals(stage);
        JsonPath insight = post(ACCOUNT, "/insights/get", "{}");
        assertEquals(List.of(output(stack, "Insight")), insight.getList("Insights.InsightArn"));
        assertEquals(stage, insight.getString("Insights[0].Name"));
        assertEquals(one ? "ResourceId" : "SeverityLabel", insight.getString("Insights[0].GroupByAttribute"));
        assertEquals(Map.of("Title", List.of(Map.of("Comparison", "PREFIX", "Value", stage))),
                insight.getMap("Insights[0].Filters"));

        JsonPath action = post(ACCOUNT, "/actionTargets/get", "{}");
        assertEquals(List.of(output(stack, "Action")), action.getList("ActionTargets.ActionTargetArn"));
        assertEquals(stage, action.getString("ActionTargets[0].Name"));
        assertEquals("action " + stage, action.getString("ActionTargets[0].Description"));

        String arn = output(stack, "Rule");
        JsonPath rule = post(ACCOUNT, "/automationrules/get", "{\"AutomationRulesArns\": [\"" + arn + "\"]}");
        assertEquals(stage, rule.getString("Rules[0].RuleName"));
        assertEquals(one ? 1 : 2, rule.getInt("Rules[0].RuleOrder"));
        assertEquals("DISABLED", rule.getString("Rules[0].RuleStatus"));
        assertEquals(true, rule.getBoolean("Rules[0].IsTerminal"));
        assertEquals("rule " + stage, rule.getString("Rules[0].Description"));
        assertEquals(Map.of("Title", List.of(Map.of("Comparison", "CONTAINS", "Value", stage))),
                rule.getMap("Rules[0].Criteria"));
        assertEquals(Map.of("Note", Map.of("Text", stage, "UpdatedBy", "stack")),
                rule.getMap("Rules[0].Actions[0].FindingFieldsUpdate"));
        assertEquals(Map.of("stage", stage),
                StackTags.others(get(ACCOUNT, "/tags/" + URLEncoder.encode(arn, StandardCharsets.UTF_8))
                .getMap("Tags")));
    }

    private static String action(String stage) {
        return """
                {"Type": "AWS::SecurityHub::ActionTarget", "Properties": {
                  "Id": "Escalate", "Name": "%1$s", "Description": "action %1$s"}}""".formatted(stage);
    }

    private static String hub(String more) {
        return """
                {"Resources": {
                  "Hub": {"Type": "AWS::SecurityHub::Hub", "Properties": {"EnableDefaultStandards": false}}%s}"""
                .formatted(more) + "}";
    }

    private static String template(String stage, String status, String more) {
        return hub("""
                ,
                  "Insight": {"Type": "AWS::SecurityHub::Insight", "DependsOn": "Hub", "Properties": {
                    "Name": "%1$s", "GroupByAttribute": "%2$s",
                    "Filters": {"Title": [{"Comparison": "PREFIX", "Value": "%1$s"}]}}},
                  "Action": %3$s,
                  "Rule": {"Type": "AWS::SecurityHub::AutomationRule", "DependsOn": ["Insight", "Action"],
                    "Properties": {"RuleName": "%1$s", "RuleOrder": %4$d, "Description": "rule %1$s", %5$s
                      "Criteria": {"Title": [{"Comparison": "CONTAINS", "Value": "%1$s"}]},
                      "Actions": [{"Type": "FINDING_FIELDS_UPDATE", "FindingFieldsUpdate": {
                        "Note": {"Text": "%1$s", "UpdatedBy": "stack"}}}],
                      "Tags": {"stage": "%1$s"}}}%6$s},
                 "Outputs": {"Insight": {"Value": {"Ref": "Insight"}}, "Action": {"Value": {"Ref": "Action"}},
                   "Rule": {"Value": {"Ref": "Rule"}}, "RuleArn": {"Value": {"Fn::GetAtt": ["Rule", "RuleArn"]}},
                   "RuleCreatedAt": {"Value": {"Fn::GetAtt": ["Rule", "CreatedAt"]}},
                   "RuleCreatedBy": {"Value": {"Fn::GetAtt": ["Rule", "CreatedBy"]}}"""
                .formatted(stage, "one".equals(stage) ? "ResourceId" : "SeverityLabel",
                        action(stage).replace("\"Properties\"", "\"DependsOn\": \"Hub\", \"Properties\""),
                        "one".equals(stage) ? 1 : 2, status, more));
    }
}
