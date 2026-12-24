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

import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** {@code AWS::XRay::SamplingRule}. */
@QuarkusTest
class CloudFormationXrayIntegrationTest {

    private static final String PREFIX = "arn:aws:xray:us-east-1:000000000000:sampling-rule/";
    private static final String KEPT = """
            {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"}}}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-xray");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aSamplingRuleIsMadeChangedReplacedAndRemovedWithTheStack() {
        String name = stack.name();
        Stack created = stack.create(template(name, "old", 10, ""));
        assertEquals(PREFIX + name, output(created, "Rule"));
        assertEquals(PREFIX + name, output(created, "RuleArn"));
        assertRule(name, "old", 10);

        String failing = CfnStackWaits.failingResourceAfter("Rule");
        stack.update(template(name, "new", 20, failing), "UPDATE_ROLLBACK_COMPLETE");
        assertRule(name, "old", 10);
        String other = name.substring(0, name.length() - 1) + (name.endsWith("x") ? "y" : "x");
        stack.update(template(other, "new", 20, failing), "UPDATE_ROLLBACK_COMPLETE");
        assertRule(name, "old", 10);
        assertNull(rule(other));

        assertEquals(PREFIX + name,
                output(stack.update(template(name, "new", 20, ""), "UPDATE_COMPLETE"), "Rule"));
        assertRule(name, "new", 20);
        assertEquals(PREFIX + other,
                output(stack.update(template(other, "new", 20, ""), "UPDATE_COMPLETE"), "Rule"));
        assertRule(other, "new", 20);
        assertNull(rule(name));

        stack.update(KEPT, "UPDATE_COMPLETE");
        assertNull(rule(other));
    }

    @Test
    void aNameThatIsTakenFails() {
        String name = stack.name();
        stack.create(KEPT);
        call("CreateSamplingRule", """
                {"SamplingRule": {"RuleName": "%s", "Priority": 5, "FixedRate": 0.5, "ReservoirSize": 1, "Version": 1,
                  "ServiceName": "*", "ServiceType": "*", "Host": "*", "HTTPMethod": "*", "URLPath": "*"}}"""
                .formatted(name));
        stack.update(template(name, "old", 10, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(name), containsString("already exists"));
        assertEquals(5, rule(name).get("Priority"));
        call("DeleteSamplingRule", "{\"RuleName\": \"" + name + "\"}");
    }

    private static void assertRule(String name, String stage, int priority) {
        Map<String, Object> rule = rule(name);
        assertEquals(priority, rule.get("Priority"));
        assertEquals(0.25f, ((Number) rule.get("FixedRate")).floatValue());
        assertEquals(stage, rule.get("ServiceName"));
        assertEquals("arn:aws:ecs:us-east-1:000000000000:cluster/" + stage, rule.get("ResourceARN"));
        assertEquals(Map.of("stage", stage), rule.get("Attributes"));
        assertEquals(stage, call("ListTagsForResource", "{\"ResourceARN\": \"" + PREFIX + name + "\"}")
                .getString("Tags.find { it.Key == 'stage' }.Value"));
    }

    private static Map<String, Object> rule(String name) {
        return call("GetSamplingRules", "{}").getMap(
                "SamplingRuleRecords.SamplingRule.find { it.RuleName == '" + name + "' }");
    }

    private static JsonPath call(String action, String body) {
        return given().contentType("application/json").header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=000000000000/20260101/us-east-1/xray/aws4_request")
                .body(body).post("/" + action).then().statusCode(200).extract().jsonPath();
    }

    private static String template(String name, String stage, int priority, String more) {
        return """
                {"Resources": {"Rule": {"Type": "AWS::XRay::SamplingRule", "Properties": {
                   "SamplingRule": {"RuleName": "%1$s", "Priority": "%3$d", "FixedRate": "0.25", "ReservoirSize": 1,
                     "ServiceName": "%2$s", "ServiceType": "*", "Host": "*", "HTTPMethod": "*", "URLPath": "*",
                     "ResourceARN": "arn:aws:ecs:us-east-1:000000000000:cluster/%2$s",
                     "Attributes": {"stage": "%2$s"}},
                   "Tags": [{"Key": "stage", "Value": "%2$s"}]}}%4$s},
                 "Outputs": {"Rule": {"Value": {"Ref": "Rule"}},
                   "RuleArn": {"Value": {"Fn::GetAtt": ["Rule", "RuleARN"]}}}}
                """.formatted(name, stage, priority, more);
    }
}
