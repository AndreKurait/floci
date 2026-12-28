package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** {@code AWS::Budgets::Budget} and {@code AWS::Budgets::BudgetsAction}. */
@QuarkusTest
class CloudFormationBudgetsIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String KEPT = """
            {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"}}}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-budgets");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aBudgetAndItsActionAreMadeChangedAndRemovedWithTheStack() {
        Stack created = stack.create(template("old", ""));
        assertEquals(stack.name(), output(created, "Budget"));
        assertEquals(stack.name(), output(created, "BudgetId"));
        String action = output(created, "ActionId");
        assertEquals(action + "|" + stack.name(), output(created, "Action"));
        assertOld(action);

        stack.update(template("new", CfnStackWaits.failingResourceAfter("Action")), "UPDATE_ROLLBACK_COMPLETE");
        assertOld(action);

        Stack updated = stack.update(template("new", ""), "UPDATE_COMPLETE");
        assertEquals(action, output(updated, "ActionId"));
        JsonPath budget = budget();
        assertEquals("250.5", budget.getString("Budget.BudgetLimit.Amount"));
        assertEquals("QUARTERLY", budget.getString("Budget.TimeUnit"));
        assertNull(budget.get("Budget.CostFilters"));
        assertNull(budget.get("Budget.TimePeriod"));
        assertEquals("AUTOMATIC", action(action).getString("Action.ApprovalModel"));
        assertEquals(90.0f, action(action).getFloat("Action.ActionThreshold.ActionThresholdValue"));
        assertEquals("STOP_EC2_INSTANCES",
                action(action).getString("Action.Definition.SsmActionDefinition.ActionSubType"));
        assertTags("new", "");
        assertTags("new", "/action/" + action);

        stack.update(KEPT, "UPDATE_COMPLETE");
        assertEquals("NotFoundException", budget().getString("__type"));
    }

    /** A budget's notifications cannot change, so another list makes another budget, under another name. */
    @Test
    void otherNotificationsReplaceABudgetWithoutAName() {
        String former = output(stack.create(unnamed(80)), "Budget");
        String latter = output(stack.update(unnamed(90), "UPDATE_COMPLETE"), "Budget");
        assertNotEquals(former, latter);
        assertEquals("NotFoundException", call("DescribeBudget", former, "").getString("__type"));
        assertEquals(90.0f, call("DescribeNotificationsForBudget", latter, "").getFloat("Notifications[0].Threshold"));
    }

    @Test
    void aNameThatIsTakenFails() {
        stack.create(KEPT);
        call("CreateBudget", null, """
                , "Budget": {"BudgetName": "%s", "BudgetType": "COST", "TimeUnit": "MONTHLY"}"""
                .formatted(stack.name()));
        stack.update(template("old", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("already exists"));
        assertEquals("MONTHLY", budget().getString("Budget.TimeUnit"));
        call("DeleteBudget", stack.name(), "");
    }

    private void assertOld(String action) {
        JsonPath budget = budget();
        assertEquals("100", budget.getString("Budget.BudgetLimit.Amount"));
        assertEquals("USD", budget.getString("Budget.BudgetLimit.Unit"));
        assertEquals("MONTHLY", budget.getString("Budget.TimeUnit"));
        assertEquals(1767225600L, budget.getLong("Budget.TimePeriod.Start"));
        assertEquals(1798761600L, budget.getLong("Budget.TimePeriod.End"));
        assertEquals(List.of("Amazon EC2"), budget.getList("Budget.CostFilters.Service"));
        JsonPath held = action(action);
        assertEquals("MANUAL", held.getString("Action.ApprovalModel"));
        assertEquals("RUN_SSM_DOCUMENTS", held.getString("Action.ActionType"));
        assertEquals(80.0f, held.getFloat("Action.ActionThreshold.ActionThresholdValue"));
        assertEquals("PERCENTAGE", held.getString("Action.ActionThreshold.ActionThresholdType"));
        assertEquals("STOP_RDS_INSTANCES", held.getString("Action.Definition.SsmActionDefinition.ActionSubType"));
        assertEquals("EMAIL", held.getString("Action.Subscribers[0].SubscriptionType"));
        assertTags("old", "");
        assertTags("old", "/action/" + action);
    }

    private void assertTags(String stage, String resource) {
        assertEquals(List.of(Map.of("Key", "stage", "Value", stage)), post("ListTagsForResource",
                "{\"ResourceARN\": \"arn:aws:budgets::" + ACCOUNT + ":budget/" + stack.name() + resource + "\"}")
                .getList("ResourceTags.findAll { !it.Key.startsWith('aws:') }"));
    }

    private String template(String stage, String more) {
        boolean old = "old".equals(stage);
        String tags = "\"ResourceTags\": [{\"Key\": \"stage\", \"Value\": \"%s\"}]".formatted(stage);
        String budget = old ? """
                "BudgetLimit": {"Amount": 100, "Unit": "USD"}, "TimeUnit": "MONTHLY",
                "TimePeriod": {"Start": "1767225600", "End": "2027-01-01T00:00:00Z"},
                "CostFilters": {"Service": ["Amazon EC2"]}""" : """
                "BudgetLimit": {"Amount": 250.5, "Unit": "USD"}, "TimeUnit": "QUARTERLY\"""";
        String action = old ? "" : "\"ApprovalModel\": \"AUTOMATIC\", ";
        return """
                {"Resources": {
                  "Budget": {"Type": "AWS::Budgets::Budget", "Properties": {
                    "Budget": {"BudgetName": "%1$s", "BudgetType": "COST", %3$s}, %2$s}},
                  "Action": {"Type": "AWS::Budgets::BudgetsAction", "Properties": {
                    "BudgetName": {"Ref": "Budget"}, "NotificationType": "ACTUAL", "ActionType": "RUN_SSM_DOCUMENTS",
                    "ActionThreshold": {"Value": %5$d, "Type": "PERCENTAGE"}, %4$s
                    "ExecutionRoleArn": "arn:aws:iam::000000000000:role/budgets",
                    "Definition": {"SsmActionDefinition": {
                      "Subtype": "%6$s", "Region": "us-east-1", "InstanceIds": ["i-01234567"]}},
                    "Subscribers": [{"Type": "EMAIL", "Address": "ops@example.com"}], %2$s}}%7$s},
                 "Outputs": {
                   "Budget": {"Value": {"Ref": "Budget"}}, "BudgetId": {"Value": {"Fn::GetAtt": ["Budget", "Id"]}},
                   "Action": {"Value": {"Ref": "Action"}},
                   "ActionId": {"Value": {"Fn::GetAtt": ["Action", "ActionId"]}}}}
                """.formatted(stack.name(), tags, budget, action, old ? 80 : 90,
                old ? "STOP_RDS_INSTANCES" : "STOP_EC2_INSTANCES", more);
    }

    private static String unnamed(int threshold) {
        return """
                {"Resources": {"Budget": {"Type": "AWS::Budgets::Budget", "Properties": {
                   "Budget": {"BudgetType": "COST", "TimeUnit": "MONTHLY", "BudgetLimit": {"Amount": 1, "Unit": "USD"}},
                   "NotificationsWithSubscribers": [{
                     "Notification": {"NotificationType": "ACTUAL", "ComparisonOperator": "GREATER_THAN",
                       "Threshold": %d},
                     "Subscribers": [{"SubscriptionType": "EMAIL", "Address": "ops@example.com"}]}]}}},
                 "Outputs": {"Budget": {"Value": {"Ref": "Budget"}}}}
                """.formatted(threshold);
    }

    private JsonPath budget() {
        return call("DescribeBudget", stack.name(), "");
    }

    private JsonPath action(String id) {
        return call("DescribeBudgetAction", stack.name(), ", \"ActionId\": \"" + id + "\"");
    }

    private static JsonPath call(String operation, String budget, String more) {
        String name = budget == null ? "" : ", \"BudgetName\": \"" + budget + "\"";
        return post(operation, "{\"AccountId\": \"" + ACCOUNT + "\"" + name + more + "}");
    }

    private static JsonPath post(String operation, String body) {
        return given().contentType("application/x-amz-json-1.1")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20260904/us-east-1/budgets/aws4_request")
                .header("X-Amz-Target", "AWSBudgetServiceGateway." + operation).body(body).post("/").jsonPath();
    }
}
