package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Who may make, change and read a cost category, by a stack or by the API. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationCostCategoryIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String CREATE = "ce:CreateCostCategoryDefinition";
    private static final String UPDATE = "ce:UpdateCostCategoryDefinition";
    private static final String DELETE = "ce:DeleteCostCategoryDefinition";
    private static final String DEFINITION = "\"RuleVersion\": \"CostCategoryExpression.v1\", \"Rules\": [{\"Value\": "
            + "\"%s\", \"Rule\": {\"Dimensions\": {\"Key\": \"SERVICE\", \"Values\": [\"AmazonS3\"]}}}]";

    @Test
    void aStackMakesAndChangesACategoryOnlyForWhoMayDoSoDirectly() {
        assertCreateRefused(caller(STACKS_ONLY, allow(UPDATE, DELETE)), category("old", ""), CREATE,
                "on resource: *");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow(CREATE, DELETE)), category("old", tag("a")), "ce:TagResource",
                "on resource: ");
        deleteStack(root);
        assertEquals(List.of(), names());

        deploy("CreateStack", caller(STACKS_ONLY, allow(CREATE, "ce:TagResource")), category("old", tag("a")),
                "CREATE_COMPLETE");
        String arn = categories().getString("CostCategoryReferences[0].CostCategoryArn");
        deploy("UpdateStack", caller(STACKS_ONLY, allow(CREATE, "ce:TagResource")), category("new", tag("a")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + UPDATE));
        assertEquals("old", categories().getString("CostCategoryReferences[0].Values[0]"));
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "ce:TagResource", arn)),
                category("old", tag("b")), "UPDATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", UPDATE, arn)), category("new", tag("b")),
                "UPDATE_COMPLETE");
        assertEquals("new", categories().getString("CostCategoryReferences[0].Values[0]"));
        deleteStack(caller(STACKS_ONLY, statement("Allow", DELETE, arn)));
        assertEquals(List.of(), names());
    }

    @Test
    void eachRequestAsksItsOwnActionOnTheCategory() {
        String here = made("here");
        String other = made("other");
        Map<String, String> caller = caller(statement("Allow", "ce:*", here));
        for (String action : List.of("DescribeCostCategoryDefinition", "UpdateCostCategoryDefinition",
                "ListTagsForResource", "TagResource", "UntagResource", "DeleteCostCategoryDefinition")) {
            allowed(caller, action, request(action, here));
            refused(caller, action, request(action, other));
        }
        refused(caller, "CreateCostCategoryDefinition", create("more"));
        refused(caller, "ListCostCategoryDefinitions", "{}");
        refused(caller, "GetCostCategories", "{\"TimePeriod\": {\"Start\": \"2026-01-01\", \"End\": \"2026-02-01\"}}");
        assertEquals(List.of("other"), names());
        assertEquals("one", categories().getString("CostCategoryReferences[0].Values[0]"));
    }

    private static String request(String action, String arn) {
        return switch (action) {
            case "UpdateCostCategoryDefinition" ->
                    "{\"CostCategoryArn\": \"" + arn + "\", " + DEFINITION.formatted("two") + "}";
            case "TagResource" ->
                    "{\"ResourceArn\": \"" + arn + "\", \"ResourceTags\": [{\"Key\": \"team\", \"Value\": \"a\"}]}";
            case "UntagResource" -> "{\"ResourceArn\": \"" + arn + "\", \"ResourceTagKeys\": [\"team\"]}";
            case "ListTagsForResource" -> "{\"ResourceArn\": \"" + arn + "\"}";
            default -> "{\"CostCategoryArn\": \"" + arn + "\"}";
        };
    }

    private static String create(String name) {
        return "{\"Name\": \"" + name + "\", " + DEFINITION.formatted("one") + "}";
    }

    private String made(String name) {
        return allowed(root, "CreateCostCategoryDefinition", create(name)).getString("CostCategoryArn");
    }

    private JsonPath categories() {
        return allowed(root, "ListCostCategoryDefinitions", "{}");
    }

    private List<String> names() {
        return categories().getList("CostCategoryReferences.Name", String.class);
    }

    private static JsonPath allowed(Map<String, String> caller, String action, String body) {
        Response response = send(caller, action, body);
        assertEquals(200, response.statusCode(), () -> action + ": " + response.asString());
        return response.jsonPath();
    }

    private static void refused(Map<String, String> caller, String action, String body) {
        assertThat(send(caller, action, body).asString(),
                containsString("is not authorized to perform: ce:" + action + " on resource: "));
    }

    private static Response send(Map<String, String> caller, String action, String body) {
        String signed = caller.get("Authorization");
        String key = signed.substring(signed.indexOf("Credential=") + "Credential=".length(), signed.indexOf('/'));
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSInsightsIndexService." + action)
                .header("Authorization", auth(key, "ce")).body(body).post("/");
    }

    private static String tag(String team) {
        return ",\"Tags\":[{\"Key\":\"team\",\"Value\":\"" + team + "\"}]";
    }

    private static String category(String value, String more) {
        return resource("AWS::CE::CostCategory", "\"Name\":\"stacks\",\"RuleVersion\":\"CostCategoryExpression.v1\","
                + "\"Rules\":\"[{\\\"Value\\\": \\\"" + value + "\\\", \\\"Rule\\\": {\\\"Dimensions\\\": {"
                + "\\\"Key\\\": \\\"SERVICE\\\", \\\"Values\\\": [\\\"AmazonS3\\\"]}}}]\"" + more);
    }
}
