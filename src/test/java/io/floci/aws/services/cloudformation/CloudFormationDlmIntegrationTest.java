package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code AWS::DLM::LifecyclePolicy}. */
@QuarkusTest
class CloudFormationDlmIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-dlm");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aLifecyclePolicyIsMadeChangedAndRemovedWithTheStack() {
        Stack created = stack.create(template("old", 7, ""));
        String id = output(created, "Policy");
        assertEquals(id, output(created, "PolicyId"));
        assertEquals("arn:aws:dlm:us-east-1:000000000000:policy/" + id, output(created, "Arn"));
        assertPolicy(id, "old", 7);

        stack.update(template("new", 14, CfnStackWaits.failingResourceAfter("Policy")), "UPDATE_ROLLBACK_COMPLETE");
        assertPolicy(id, "old", 7);

        assertEquals(id, output(stack.update(template("new", 14, ""), "UPDATE_COMPLETE"), "Policy"));
        assertPolicy(id, "new", 14);

        stack.update("""
                {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"}}}""", "UPDATE_COMPLETE");
        policy(id, 404);
    }

    private static void assertPolicy(String id, String stage, int count) {
        JsonPath held = policy(id, 200);
        assertEquals(stage, held.getString("Policy.Description"));
        assertEquals("old".equals(stage) ? "ENABLED" : "DISABLED", held.getString("Policy.State"));
        assertEquals("arn:aws:iam::000000000000:role/" + stage, held.getString("Policy.ExecutionRoleArn"));
        assertEquals(count, held.getInt("Policy.PolicyDetails.Schedules[0].RetainRule.Count"));
        assertEquals("backup", held.getString("Policy.PolicyDetails.TargetTags[0].Key"));
        assertEquals(Map.of("stage", stage), StackTags.others(held.getMap("Policy.Tags")));
    }

    private static JsonPath policy(String id, int status) {
        return given().header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=000000000000/20260101/us-east-1/dlm/aws4_request")
                .get("/policies/" + id).then().statusCode(status).extract().jsonPath();
    }

    private static String template(String stage, int count, String more) {
        return """
                {"Resources": {"Policy": {"Type": "AWS::DLM::LifecyclePolicy", "Properties": {
                   "Description": "%1$s", "State": "%2$s", "ExecutionRoleArn": "arn:aws:iam::000000000000:role/%1$s",
                   "PolicyDetails": {"PolicyType": "EBS_SNAPSHOT_MANAGEMENT", "ResourceTypes": ["VOLUME"],
                     "TargetTags": [{"Key": "backup", "Value": "true"}],
                     "Schedules": [{"Name": "daily", "CreateRule": {"Interval": "24", "IntervalUnit": "HOURS"},
                       "RetainRule": {"Count": "%3$d"}}]},
                   "Tags": [{"Key": "stage", "Value": "%1$s"}]}}%4$s},
                 "Outputs": {"Policy": {"Value": {"Ref": "Policy"}},
                   "PolicyId": {"Value": {"Fn::GetAtt": ["Policy", "PolicyId"]}},
                   "Arn": {"Value": {"Fn::GetAtt": ["Policy", "Arn"]}}}}
                """.formatted(stage, "old".equals(stage) ? "ENABLED" : "DISABLED", count, more);
    }
}
