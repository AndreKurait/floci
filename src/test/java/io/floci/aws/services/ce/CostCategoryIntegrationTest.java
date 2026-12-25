package io.floci.aws.services.ce;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.Tag;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Cost categories in the answers of Cost Explorer. The tests' clock starts in January 2026. */
@QuarkusTest
class CostCategoryIntegrationTest {

    private static final String ACCOUNT = "555566668162";
    private static final String BOTH_MONTHS = "\"TimePeriod\": {\"Start\": \"2025-12-01\", \"End\": \"2026-02-01\"}";
    private static final String MONTHLY = ", \"Granularity\": \"MONTHLY\", \"Metrics\": [\"UnblendedCost\"]";
    private static final String BY_TEAM = ", \"GroupBy\": [{\"Type\": \"COST_CATEGORY\", \"Key\": \"Team\"}]";

    @Inject
    MutableClock clock;

    private String account = ACCOUNT;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void startInJanuary() {
        clock.reset();
    }

    @Test
    void costsAreFilteredAndGroupedByTheCategoriesOfTheirMonth() {
        bucket("cost-category-a", "red", 1);
        bucket("cost-category-b", "blue", 2);
        String arn = call("CreateCostCategoryDefinition", """
                {"Name": "Team", "RuleVersion": "CostCategoryExpression.v1", "DefaultValue": "shared", "Rules": [
                  {"Type": "INHERITED_VALUE", "InheritedValue": {"DimensionName": "TAG", "DimensionKey": "team"}}]}""")
                .getString("CostCategoryArn");
        call("CreateCostCategoryDefinition", """
                {"Name": "Unit", "RuleVersion": "CostCategoryExpression.v1", "Rules": [
                  {"Value": "warm", "Rule": {"CostCategories": {"Key": "Team", "Values": ["red"]}}}]}""");

        JsonPath costs = call("GetCostAndUsage", "{" + BOTH_MONTHS + MONTHLY + BY_TEAM + "}");
        assertEquals(List.of("Team$"), keys(costs, 0));
        assertEquals(List.of("Team$blue", "Team$red", "Team$shared"), keys(costs, 1));
        assertEquals(List.of(Map.of("Type", "COST_CATEGORY", "Key", "Team")), costs.getList("GroupDefinitions"));
        double red = amount(costs, "Team$red");
        assertTrue(red > 0);
        assertEquals(2 * red, amount(costs, "Team$blue"), red / 1000);

        for (String filter : List.of("{\"Key\": \"Team\", \"Values\": [\"red\"]}",
                "{\"Key\": \"Unit\", \"Values\": [\"warm\"]}")) {
            JsonPath filtered = call("GetCostAndUsage", "{" + BOTH_MONTHS + MONTHLY
                    + ", \"Filter\": {\"CostCategories\": " + filter + "}}");
            assertNull(filtered.get("ResultsByTime[0].Total.UnblendedCost"));
            assertEquals(red, filtered.getDouble("ResultsByTime[1].Total.UnblendedCost.Amount"), red / 1000);
        }

        assertEquals(List.of("Team", "Unit"), categories("").getList("CostCategoryNames"));
        assertNull(categories("").get("CostCategoryValues"));
        assertEquals(List.of("Unit"), categories(", \"SearchString\": \"ni\"").getList("CostCategoryNames"));
        JsonPath values = categories(", \"CostCategoryName\": \"Team\"");
        assertEquals(List.of("blue", "red", "shared"), values.getList("CostCategoryValues"));
        assertEquals(List.of(3, 3), List.of(values.getInt("ReturnSize"), values.getInt("TotalSize")));
        String sorted = ", \"CostCategoryName\": \"Team\", \"SortBy\": [{\"Key\": \"UnblendedCost\"%s}]%s";
        assertEquals(List.of("blue", "red"), categories(sorted.formatted("", ", \"MaxResults\": 2"))
                .getList("CostCategoryValues"));
        assertEquals(List.of("shared", "red", "blue"),
                categories(sorted.formatted(", \"SortOrder\": \"ASCENDING\"", "")).getList("CostCategoryValues"));
        for (String refused : List.of(", \"MaxResults\": 2", sorted.formatted("", ", \"SearchString\": \"r\""),
                sorted.formatted("", ", \"MaxResults\": 1001"), ", \"SortBy\": [{\"Key\": \"Name\"}]")) {
            assertEquals("ValidationException", categories(refused).getString("__type"), refused);
        }
        assertEquals(List.of(), call("GetCostCategories",
                "{\"TimePeriod\": {\"Start\": \"2025-12-01\", \"End\": \"2026-01-01\"}}").getList("CostCategoryNames"));

        call("UpdateCostCategoryDefinition", """
                {"CostCategoryArn": "%s", "RuleVersion": "CostCategoryExpression.v1", "Rules": [
                  {"Value": "all", "Rule": {"Dimensions": {"Key": "LINKED_ACCOUNT", "Values": ["%s"]}}}],
                 "EffectiveStart": "2025-12-01T00:00:00Z"}""".formatted(arn, ACCOUNT));
        costs = call("GetCostAndUsage", "{" + BOTH_MONTHS + MONTHLY + BY_TEAM + "}");
        assertEquals(List.of(List.of("Team$all"), List.of("Team$all")), List.of(keys(costs, 0), keys(costs, 1)));
        assertEquals("2026-01-01T00:00:00Z", call("DeleteCostCategoryDefinition",
                "{\"CostCategoryArn\": \"" + arn + "\"}").getString("EffectiveEnd"));
        costs = call("GetCostAndUsage", "{" + BOTH_MONTHS + MONTHLY + BY_TEAM + "}");
        assertEquals(List.of(List.of("Team$all"), List.of("Team$")), List.of(keys(costs, 0), keys(costs, 1)));
    }

    @Test
    void aCategoryIsListedDescribedAndTaggedThroughTheApi() {
        account = "555566668164";
        String arn = call("CreateCostCategoryDefinition", """
                {"Name": "Tagged", "RuleVersion": "CostCategoryExpression.v1", "DefaultValue": "all",
                 "Rules": [{"Value": "A", "Rule": {"Tags": {"Key": "none", "Values": ["1"]}}}],
                 "ResourceTags": [{"Key": "owner", "Value": "me"}]}""").getString("CostCategoryArn");
        String named = "{\"CostCategoryArn\": \"" + arn + "\"}";
        assertEquals("Tagged", call("DescribeCostCategoryDefinition", named).getString("CostCategory.Name"));
        assertTrue(call("ListCostCategoryDefinitions", "{}").getList("CostCategoryReferences.CostCategoryArn")
                .contains(arn));
        assertEquals(List.of(),
                call("ListCostCategoryResourceAssociations", named).getList("CostCategoryResourceAssociations"));

        String tagged = "{\"ResourceArn\": \"" + arn + "\"%s}";
        call("TagResource", tagged.formatted(", \"ResourceTags\": [{\"Key\": \"cost\", \"Value\": \"1\"}]"));
        call("UntagResource", tagged.formatted(", \"ResourceTagKeys\": [\"owner\"]"));
        assertEquals(List.of(Map.of("Key", "cost", "Value", "1")),
                call("ListTagsForResource", tagged.formatted("")).getList("ResourceTags"));
        assertEquals("ResourceNotFoundException",
                call("ListTagsForResource", tagged.formatted("").replace("costcategory/", "costcategory/0"))
                        .getString("__type"));
    }

    private static void bucket(String name, String team, int megabytes) {
        try (S3Client s3 = AwsTestClients.create(S3Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            s3.createBucket(request -> request.bucket(name));
            s3.putBucketTagging(request -> request.bucket(name).tagging(tags -> tags.tagSet(
                    Tag.builder().key("team").value(team).build())));
            s3.putObject(request -> request.bucket(name).key("data"),
                    RequestBody.fromBytes(new byte[megabytes * 1024 * 1024]));
        }
    }

    private static List<String> keys(JsonPath costs, int month) {
        return costs.<String>getList("ResultsByTime[" + month + "].Groups.Keys.flatten()").stream().sorted().toList();
    }

    private static double amount(JsonPath costs, String key) {
        return costs.getDouble("ResultsByTime[1].Groups.find { it.Keys.contains('" + key.replace("$", "\\$")
                + "') }.Metrics.UnblendedCost.Amount");
    }

    private JsonPath categories(String more) {
        return call("GetCostCategories", "{" + BOTH_MONTHS + more + "}");
    }

    private JsonPath call(String action, String body) {
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSInsightsIndexService." + action)
                .header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=" + account + "/20260101/us-east-1/ce/aws4_request")
                .body(body).post("/").then().extract().jsonPath();
    }
}
