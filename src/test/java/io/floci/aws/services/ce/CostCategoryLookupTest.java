package io.floci.aws.services.ce;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.UsageLine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the rules of cost categories make of a usage line. */
class CostCategoryLookupTest {

    private static final Instant JANUARY = Instant.parse("2026-01-01T00:00:00Z");
    private static final UsageLine TAGGED = line(JANUARY, "AmazonEC2", Map.of("Project", "Alpha", "empty", ""));

    @ParameterizedTest
    @CsvSource(delimiter = ';', textBlock = """
            {"Dimensions": {"Key": "LINKED_ACCOUNT", "Values": ["111122223333"]}}; true
            {"Dimensions": {"Key": "LINKED_ACCOUNT_NAME", "Values": ["Data"], "MatchOptions": ["STARTS_WITH"]}}; true
            {"Dimensions": {"Key": "LINKED_ACCOUNT_NAME", "Values": ["1111"], "MatchOptions": ["STARTS_WITH"]}}; false
            {"Dimensions": {"Key": "USAGE_TYPE", "Values": ["micro"], "MatchOptions": ["ENDS_WITH"]}}; true
            {"Dimensions": {"Key": "USAGE_TYPE", "Values": ["usage:T3"], "MatchOptions": ["CONTAINS"]}}; false
            {"Dimensions": {"Key": "USAGE_TYPE", "Values": ["usage:T3"], "MatchOptions": ["CONTAINS", "CASE_INSENSITIVE"]}}; true
            {"Dimensions": {"Key": "SERVICE_CODE", "Values": ["amazonec2"]}}; false
            {"Dimensions": {"Key": "BILLING_ENTITY", "Values": ["AWS Marketplace", "AWS"]}}; true
            {"Tags": {"Key": "Owner", "MatchOptions": ["ABSENT"]}}; true
            {"Tags": {"Key": "Project", "MatchOptions": ["ABSENT"]}}; false
            {"Not": {"Tags": {"Key": "Owner", "Values": ["me"]}}}; true
            {"And": [{"Tags": {"Key": "Project", "Values": ["Alpha"]}}, {"Dimensions": {"Key": "RECORD_TYPE", "Values": ["Credit"]}}]}; false
            {"Or": [{"Tags": {"Key": "Project", "Values": ["Alpha"]}}, {"Dimensions": {"Key": "RECORD_TYPE", "Values": ["Credit"]}}]}; true
            {"ProductAttributes": {"Key": "model", "Values": ["Claude"]}}; false
            {"Not": {"ProductAttributes": {"Key": "model", "Values": ["Claude"]}}}; true
            {"And": [], "Tags": {"Key": "Project", "Values": ["Alpha"]}}; true
            """)
    void aRuleTakesTheConditionsOfAws(String rule, boolean matches) {
        CostCategoryLookup values = values(category("Team", null,
                "[{\"Value\": \"yes\", \"Rule\": " + rule + "}]"));

        assertEquals(matches ? "yes" : null, values.value("Team", TAGGED));
    }

    @Test
    void anInheritedValueIsTheTagsOrTheAccountsName() {
        CostCategoryLookup values = values(
                category("Project", "none", inherited("\"TAG\", \"DimensionKey\": \"Project\"")),
                category("Empty", "none", inherited("\"TAG\", \"DimensionKey\": \"empty\"")),
                category("Account", null, inherited("\"LINKED_ACCOUNT_NAME\"")));

        assertEquals(List.of("Alpha", "none", "Data platform"),
                Stream.of("Project", "Empty", "Account").map(name -> values.value(name, TAGGED)).toList());
    }

    @Test
    void aFilterFindsCostsByTheirValueOrForHavingNone() {
        CostCategoryLookup values = values(category("Team", null, """
                [{"Value": "A", "Rule": {"Tags": {"Key": "Project", "Values": ["Alpha"]}}}]"""));
        UsageLine other = line(JANUARY, "AmazonEC2", Map.of());

        String a = "{\"CostCategories\": {\"Key\": \"Team\", \"Values\": [\"A\"]}}";
        assertTrue(matches(a, TAGGED, values));
        assertFalse(matches(a, other, values));
        for (String none : List.of("{\"CostCategories\": {\"MatchOptions\": [\"ABSENT\"]}}",
                "{\"CostCategories\": {\"Key\": \"Team\", \"MatchOptions\": [\"ABSENT\"]}}",
                "{\"CostCategories\": {\"Key\": \"Team\", \"Values\": [\"\"]}}",
                "{\"Tags\": {\"MatchOptions\": [\"ABSENT\"]}}")) {
            assertFalse(matches(none, TAGGED, values), none);
            assertTrue(matches(none, other, values), none);
        }
        for (String refused : List.of("{\"CostCategories\": {\"Key\": \"Team\"}}",
                "{\"CostCategories\": {\"Values\": [\"A\"]}}",
                "{\"CostCategories\": {\"Key\": \"Team\", \"Values\": [\"A\"], \"MatchOptions\": [\"ABSENT\"]}}",
                "{\"Tags\": {\"Key\": \"Team\", \"Values\": [\"A\"], \"MatchOptions\": [\"ABSENT\"]}}",
                "{\"Tags\": {\"Key\": \"Project\", \"Values\": [\"A\"]}, \"Not\": " + a + "}")) {
            assertEquals("ValidationException",
                    assertThrows(AwsException.class, () -> matches(refused, TAGGED, values), refused).getErrorCode());
        }
    }

    @Test
    void onlyBedrocksCostsCanHaveNoProductAttribute() {
        String none = "{\"ProductAttributes\": {\"Key\": \"model\", \"MatchOptions\": [\"ABSENT\"]}}";

        assertTrue(matches(none, line(JANUARY, "AmazonBedrock", Map.of()), values()));
        assertFalse(matches(none, TAGGED, values()));
    }

    private static boolean matches(String filter, UsageLine line, CostCategoryLookup values) {
        JsonNode expression = json(filter);
        FilterExpressionEvaluator.check(expression);
        return FilterExpressionEvaluator.matches(expression, line, values);
    }

    private static CostCategoryLookup values(CostCategory... categories) {
        return new CostCategoryLookup(List.of(categories),
                id -> "111122223333".equals(id) ? "Data platform" : id);
    }

    private static String inherited(String dimension) {
        return "[{\"Type\": \"INHERITED_VALUE\", \"InheritedValue\": {\"DimensionName\": " + dimension + "}}]";
    }

    private static CostCategory category(String name, String defaultValue, String rules) {
        return new CostCategory(name, "arn:aws:ce::111122223333:costcategory/" + name,
                List.of(new CostCategory.Definition(JANUARY, null, null, json(rules), defaultValue, null)), Map.of());
    }

    private static UsageLine line(Instant start, String service, Map<String, String> tags) {
        return new UsageLine(start, start.plusSeconds(3600), service, "eu-west-1", "BoxUsage:t3.micro", "RunInstances",
                UsageLine.RECORD_TYPE_USAGE, "111122223333", null, tags, 1, "Hrs");
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }
}
