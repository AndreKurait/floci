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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** {@code AWS::CE::CostCategory}. */
@QuarkusTest
class CloudFormationCostCategoryIntegrationTest {

    private static final String SPLIT = """
            , "SplitChargeRules": "[{\\"Source\\": \\"rest\\", \\"Targets\\": [\\"old\\"], \\"Method\\": \\"EVEN\\"}]\"""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-cost-category");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aCategoryIsMadeChangedReplacedAndRemovedWithTheStack() {
        Stack created = stack.create(template("CfnTeam", "old", "a", ", \"DefaultValue\": \"rest\"" + SPLIT, ""));
        String arn = output(created, "Ref");
        assertEquals(arn, output(created, "Arn"));
        assertEquals(describe(arn).getString("CostCategory.EffectiveStart"), output(created, "Start"));
        assertHeld(arn, "old", "rest", "a");
        assertEquals("old", describe(arn).getString("CostCategory.SplitChargeRules[0].Targets[0]"));

        stack.update(template("CfnTeam", "new", "b", "", CfnStackWaits.failingResourceAfter("Category")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertHeld(arn, "old", "rest", "a");
        assertEquals("old", describe(arn).getString("CostCategory.SplitChargeRules[0].Targets[0]"));

        Stack updated = stack.update(template("CfnTeam", "new", "b", "", ""), "UPDATE_COMPLETE");
        assertEquals(arn, output(updated, "Ref"));
        assertHeld(arn, "new", null, "b");
        assertNull(describe(arn).get("CostCategory.SplitChargeRules"));

        String renamed = output(stack.update(template("CfnGroup", "new", "b", "", ""), "UPDATE_COMPLETE"), "Ref");
        assertNotEquals(arn, renamed);
        assertHeld(renamed, "new", null, "b");
        assertEquals(List.of("CfnGroup"), names());

        stack.update("""
                {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"}}}""", "UPDATE_COMPLETE");
        assertEquals("ResourceNotFoundException", describe(renamed).getString("__type"));
        assertEquals(List.of(), names());
    }

    private static void assertHeld(String arn, String value, String defaultValue, String team) {
        JsonPath held = describe(arn);
        assertEquals(value, held.getString("CostCategory.Rules[0].Value"));
        assertEquals(List.of("AmazonS3"), held.getList("CostCategory.Rules[0].Rule.Dimensions.Values"));
        assertEquals(defaultValue, held.getString("CostCategory.DefaultValue"));
        assertEquals(team, call("ListTagsForResource", "{\"ResourceArn\": \"" + arn + "\"}")
                .getString("ResourceTags.find { it.Key == 'team' }.Value"));
    }

    private static List<String> names() {
        return call("ListCostCategoryDefinitions", "{}").getList("CostCategoryReferences.Name", String.class).stream()
                .filter(name -> name.startsWith("Cfn")).toList();
    }

    private static JsonPath describe(String arn) {
        return call("DescribeCostCategoryDefinition", "{\"CostCategoryArn\": \"" + arn + "\"}");
    }

    private static JsonPath call(String action, String body) {
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSInsightsIndexService." + action)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=000000000000/20260101/us-east-1/ce/aws4_request")
                .body(body).post("/").then().extract().jsonPath();
    }

    private static String template(String name, String value, String team, String properties, String more) {
        return """
                {"Resources": {
                  "Category": {"Type": "AWS::CE::CostCategory", "Properties": {
                    "Name": "%s", "RuleVersion": "CostCategoryExpression.v1",
                    "Rules": "[{\\"Value\\": \\"%s\\", \\"Rule\\": {\\"Dimensions\\": {\\"Key\\": \\"SERVICE_CODE\\",\
                 \\"Values\\": [\\"AmazonS3\\"]}}}]",
                    "Tags": [{"Key": "team", "Value": "%s"}]%s}}%s},
                 "Outputs": {
                   "Ref": {"Value": {"Ref": "Category"}},
                   "Arn": {"Value": {"Fn::GetAtt": ["Category", "Arn"]}},
                   "Start": {"Value": {"Fn::GetAtt": ["Category", "EffectiveStart"]}}}}
                """.formatted(name, value, team, properties, more);
    }
}
