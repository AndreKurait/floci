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

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code AWS::CE::AnomalyMonitor} and {@code AWS::CE::AnomalySubscription}. */
@QuarkusTest
class CloudFormationCostAnomalyIntegrationTest {

    private static final String EXPRESSION = """
            "ThresholdExpression": "{\\"Dimensions\\": {\\"Key\\": \\"ANOMALY_TOTAL_IMPACT_PERCENTAGE\\",\
             \\"MatchOptions\\": [\\"GREATER_THAN_OR_EQUAL\\"], \\"Values\\": [\\"40\\"]}}\"""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-anomaly");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aMonitorAndItsSubscriptionAreMadeChangedAndRemovedWithTheStack() {
        Stack created = stack.create(template("old", "DAILY", "\"Threshold\": \"100\"", ""));
        String monitor = output(created, "Monitor");
        String subscription = output(created, "Subscription");
        assertEquals(monitor, output(created, "MonitorArn"));
        assertEquals("000000000000", output(created, "Account"));
        assertHeld(monitor, subscription, "old", "DAILY", "ANOMALY_TOTAL_IMPACT_ABSOLUTE", "100");

        stack.update(template("new", "WEEKLY", EXPRESSION, CfnStackWaits.failingResourceAfter("Subscription")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertHeld(monitor, subscription, "old", "DAILY", "ANOMALY_TOTAL_IMPACT_ABSOLUTE", "100");

        Stack updated = stack.update(template("new", "WEEKLY", EXPRESSION, ""), "UPDATE_COMPLETE");
        assertEquals(monitor, output(updated, "Monitor"));
        assertEquals(subscription, output(updated, "Subscription"));
        assertHeld(monitor, subscription, "new", "WEEKLY", "ANOMALY_TOTAL_IMPACT_PERCENTAGE", "40");

        stack.update("""
                {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"}}}""", "UPDATE_COMPLETE");
        assertEquals("UnknownMonitorException", monitors(monitor).getString("__type"));
        assertEquals("UnknownSubscriptionException", subscriptions(subscription).getString("__type"));
    }

    private static void assertHeld(String monitor, String subscription, String stage, String frequency, String key,
                                   String threshold) {
        JsonPath held = monitors(monitor);
        assertEquals(stage, held.getString("AnomalyMonitors[0].MonitorName"));
        assertEquals(List.of("111122223333"),
                held.getList("AnomalyMonitors[0].MonitorSpecification.Dimensions.Values"));
        held = subscriptions(subscription);
        assertEquals(stage, held.getString("AnomalySubscriptions[0].SubscriptionName"));
        assertEquals(frequency, held.getString("AnomalySubscriptions[0].Frequency"));
        assertEquals(List.of(monitor), held.getList("AnomalySubscriptions[0].MonitorArnList"));
        assertEquals(stage + "@example.com", held.getString("AnomalySubscriptions[0].Subscribers[0].Address"));
        String dimensions = "AnomalySubscriptions[0].ThresholdExpression.Dimensions.";
        assertEquals(key, held.getString(dimensions + "Key"));
        assertEquals(List.of(threshold), held.getList(dimensions + "Values"));
        assertEquals("ce", call("ListTagsForResource", "{\"ResourceArn\": \"" + subscription + "\"}")
                .getString("ResourceTags.find { it.Key == 'team' }.Value"));
    }

    private static JsonPath monitors(String arn) {
        return call("GetAnomalyMonitors", "{\"MonitorArnList\": [\"" + arn + "\"]}");
    }

    private static JsonPath subscriptions(String arn) {
        return call("GetAnomalySubscriptions", "{\"SubscriptionArnList\": [\"" + arn + "\"]}");
    }

    private static JsonPath call(String action, String body) {
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSInsightsIndexService." + action)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=000000000000/20260101/us-east-1/ce/aws4_request")
                .body(body).post("/").then().extract().jsonPath();
    }

    private static String template(String stage, String frequency, String threshold, String more) {
        return """
                {"Resources": {
                  "Monitor": {"Type": "AWS::CE::AnomalyMonitor", "Properties": {
                    "MonitorName": "%1$s", "MonitorType": "CUSTOM",
                    "MonitorSpecification":
                      "{\\"Dimensions\\": {\\"Key\\": \\"LINKED_ACCOUNT\\", \\"Values\\": [\\"111122223333\\"]}}"}},
                  "Subscription": {"Type": "AWS::CE::AnomalySubscription", "Properties": {
                    "SubscriptionName": "%1$s", "MonitorArnList": [{"Ref": "Monitor"}], "Frequency": "%2$s", %3$s,
                    "Subscribers": [{"Type": "EMAIL", "Address": "%1$s@example.com"}],
                    "ResourceTags": [{"Key": "team", "Value": "ce"}]}}%4$s},
                 "Outputs": {
                   "Monitor": {"Value": {"Ref": "Monitor"}}, "Subscription": {"Value": {"Ref": "Subscription"}},
                   "MonitorArn": {"Value": {"Fn::GetAtt": ["Monitor", "MonitorArn"]}},
                   "Account": {"Value": {"Fn::GetAtt": ["Subscription", "AccountId"]}}}}
                """.formatted(stage, frequency, threshold, more);
    }
}
