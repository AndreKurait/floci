package io.floci.aws.services.ce;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.UsageLine;
import io.floci.aws.services.ce.model.CostCategory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the rules of cost categories make of a usage line. */
class CostCategoryValuesTest {

    private static final Instant JANUARY = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant FEBRUARY = Instant.parse("2026-02-01T00:00:00Z");
    private static final UsageLine TAGGED = line(JANUARY, "AmazonEC2", Map.of("Project", "Alpha", "empty", ""));

    @Test
    void theFirstRuleThatMatchesGivesTheValueAndTheDefaultTheRest() {
        CostCategoryValues values = values(category("Department", "IT", """
                [{"Value": "Engineering", "Rule": {"Tags": {"Key": "Project", "Values": ["Alpha", "Beta"]}}},
                 {"Value": "Marketing", "Type": "REGULAR",
                  "Rule": {"Dimensions": {"Key": "REGION", "Values": ["eu-west-1"]}}}]"""));

        assertEquals("Engineering", values.value("Department", TAGGED));
        assertEquals("Marketing", values.value("Department", line(JANUARY, "AmazonS3", Map.of("Project", "Gamma"))));
        CostCategoryValues noDefault = values(category("Department", null, """
                [{"Value": "Engineering", "Rule": {"Tags": {"Key": "Project", "Values": ["Beta"]}}}]"""));
        assertNull(noDefault.value("Department", TAGGED));
        assertEquals(Map.of(), noDefault.of(TAGGED));
        assertNull(noDefault.value("Unknown", TAGGED));
    }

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
            """)
    void aRuleTakesTheConditionsOfAws(String rule, boolean matches) {
        CostCategoryValues values = values(category("Team", null,
                "[{\"Value\": \"yes\", \"Rule\": " + rule + "}]"));

        assertEquals(matches ? "yes" : null, values.value("Team", TAGGED));
    }

    @Test
    void anInheritedValueIsTheTagsOrTheAccountsName() {
        CostCategoryValues values = values(
                category("Project", "none", inherited("\"TAG\", \"DimensionKey\": \"Project\"")),
                category("Empty", "none", inherited("\"TAG\", \"DimensionKey\": \"empty\"")),
                category("Account", null, inherited("\"LINKED_ACCOUNT_NAME\"")));

        assertEquals(Map.of("Project", "Alpha", "Empty", "none", "Account", "Data platform"), values.of(TAGGED));
    }

    @Test
    void aCategoryMayUseTheValuesOfAnotherButNotItsOwn() {
        CostCategoryValues values = values(
                category("Unit", "other", """
                        [{"Value": "BU1", "Rule": {"CostCategories": {"Key": "Team", "Values": ["Team1", "Team2"]}}}]"""),
                category("Team", null, """
                        [{"Value": "Team1", "Rule": {"CostCategories": {"Key": "Unit", "Values": ["other"]}}},
                         {"Value": "Team2", "Rule": {"Dimensions": {"Key": "SERVICE", "Values": ["AmazonEC2"]}}}]"""));

        assertEquals("BU1", values.value("Unit", TAGGED));
        assertEquals("other", values.value("Unit", line(JANUARY, "AmazonS3", Map.of())));
    }

    @Test
    void eachMonthHasTheRulesThatWereInEffectInIt() {
        CostCategory category = category("Team", "old", "[]")
                .with(new CostCategory.Definition(FEBRUARY, null, json("[]"), "new", null));
        CostCategoryValues values = values(category);

        assertEquals("old", values.value("Team", TAGGED));
        assertEquals("new", values.value("Team", line(FEBRUARY, "AmazonEC2", Map.of())));
        assertNull(values.value("Team", line(JANUARY.minusSeconds(1), "AmazonEC2", Map.of())));
        CostCategoryValues ended = values(category.endedAt(FEBRUARY));
        assertEquals("old", ended.value("Team", TAGGED));
        assertNull(ended.value("Team", line(FEBRUARY, "AmazonEC2", Map.of())));
    }

    @Test
    void aFilterFindsCostsByTheirValueOrForHavingNone() {
        CostCategoryValues values = values(category("Team", null, """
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

    private static boolean matches(String filter, UsageLine line, CostCategoryValues values) {
        JsonNode expression = json(filter);
        FilterExpressionEvaluator.check(expression);
        return FilterExpressionEvaluator.matches(expression, line, values);
    }

    private static CostCategoryValues values(CostCategory... categories) {
        return new CostCategoryValues(List.of(categories),
                id -> "111122223333".equals(id) ? "Data platform" : id);
    }

    private static String inherited(String dimension) {
        return "[{\"Type\": \"INHERITED_VALUE\", \"InheritedValue\": {\"DimensionName\": " + dimension + "}}]";
    }

    private static CostCategory category(String name, String defaultValue, String rules) {
        return new CostCategory("arn:aws:ce::111122223333:costcategory/" + name, name, Map.of(),
                List.of(new CostCategory.Definition(JANUARY, null, json(rules), defaultValue, null)));
    }

    private static UsageLine line(Instant start, String service, Map<String, String> tags) {
        return new UsageLine(start, start.plusSeconds(3600), service, "eu-west-1", "BoxUsage:t3.micro", "RunInstances",
                UsageLine.RECORD_TYPE_USAGE, "111122223333", null, tags, 1, "Hrs");
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }
}
