package io.floci.aws.services.ce;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ce.model.CostCategory;
import io.floci.aws.testing.MutableClock;
import io.floci.core.storage.StorageJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CostCategoryServiceTest {

    private static final String ACCOUNT = "111122223333";
    private static final String ALL = """
            [{"Value": "A", "Rule": {"Dimensions": {"Key": "SERVICE", "Values": ["AmazonS3"]}}}]""";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final AccountAwareStorageBackend<CostCategory> stored = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final MutableClock clock = new MutableClock();
    private final CostCategoryService service = new CostCategoryService(stored, mapper,
            new RegionResolver("us-east-1", ACCOUNT), UnaryOperator.identity(), clock);

    @Test
    void aChangeHoldsFromAMonthOnAndKeepsWhatWasBefore() {
        ObjectNode made = service.create(request("Team", ALL, "2025-10-01T00:00:00Z").put("DefaultValue", "rest"));
        String arn = text(made, "CostCategoryArn");
        assertTrue(arn.startsWith("arn:aws:ce::" + ACCOUNT + ":costcategory/"), arn);
        assertEquals("2025-10-01T00:00:00Z", text(made, "EffectiveStart"));

        String twice = "[" + ALL.substring(1, ALL.length() - 1) + "," + ALL.substring(1);
        JsonNode changed = service.update(update(arn, twice));
        assertEquals("2026-01-01T00:00:00Z", text(changed, "EffectiveStart"));
        JsonNode before = describe(arn, "2025-12-31T23:59:59Z");
        assertEquals(List.of("2025-10-01T00:00:00Z", "2025-12-31T23:59:59Z", "rest", "Team",
                        "CostCategoryExpression.v1"),
                List.of(text(before, "EffectiveStart"), text(before, "EffectiveEnd"), text(before, "DefaultValue"),
                        text(before, "Name"), text(before, "RuleVersion")));
        assertEquals(mapper.readTree(ALL), before.path("Rules"));
        JsonNode now = describe(arn, null);
        assertFalse(now.has("EffectiveEnd"));
        assertFalse(now.has("DefaultValue"));
        assertEquals(2, now.path("Rules").size());
        assertEquals("[{\"Component\":\"COST_EXPLORER\",\"Status\":\"APPLIED\"}]",
                now.path("ProcessingStatus").toString());
        assertError("ResourceNotFoundException", () -> describe(arn, "2025-09-30T00:00:00Z"));

        // From an earlier month on it replaces every later definition.
        service.update(update(arn, ALL).put("EffectiveStart", "2025-11-01T01:00:00+01:00"));
        assertEquals("2025-11-01T00:00:00Z", text(describe(arn, "2025-12-31T00:00:00Z"), "EffectiveStart"));
        assertEquals("2025-11-01T00:00:00Z", text(describe(arn, null), "EffectiveStart"));
        assertEquals("2025-10-31T23:59:59Z", text(describe(arn, "2025-10-31T00:00:00Z"), "EffectiveEnd"));
    }

    @Test
    void aCategoryThatUpstreamsImageStoredIsReadWithAllItsDefinitions() {
        String arn = "arn:aws:ce::" + ACCOUNT + ":costcategory/0f0f";
        stored.putForAccount(ACCOUNT, arn, StorageJson.mapper().readValue("""
                {"name": "Team", "arn": "%s", "definitions": [
                  {"effectiveStart": "2025-10-01T00:00:00Z", "endsBefore": "2025-12-01T00:00:00Z",
                   "ruleVersion": "CostCategoryExpression.v1", "rules": %s, "defaultValue": "rest",
                   "splitChargeRules": [{"Source": "A", "Targets": ["B"], "Method": "EVEN"}]},
                  {"effectiveStart": "2025-12-01T00:00:00Z", "endsBefore": null,
                   "ruleVersion": "CostCategoryExpression.v1", "rules": %s, "defaultValue": null,
                   "splitChargeRules": null}], "tags": {"k": "v"}}""".formatted(arn, ALL, ALL), CostCategory.class));

        JsonNode before = describe(arn, "2025-11-30T00:00:00Z");
        assertEquals(List.of("Team", "2025-10-01T00:00:00Z", "2025-11-30T23:59:59Z", "rest"),
                List.of(text(before, "Name"), text(before, "EffectiveStart"), text(before, "EffectiveEnd"),
                        text(before, "DefaultValue")));
        assertEquals("EVEN", before.path("SplitChargeRules").path(0).path("Method").asString());
        JsonNode now = describe(arn, null);
        assertEquals("2025-12-01T00:00:00Z", text(now, "EffectiveStart"));
        assertEquals(mapper.readTree(ALL), now.path("Rules"));
        assertEquals(List.of(false, false, false),
                List.of(now.has("EffectiveEnd"), now.has("DefaultValue"), now.has("SplitChargeRules")));
        assertEquals(Map.of("k", "v"), service.storedTags(arn));
    }

    @Test
    void aDeletedCategoryKeepsTheMonthsBeforeThisOne() {
        String arn = text(service.create(request("Team", ALL, "2025-12-01T00:00:00Z")), "CostCategoryArn");
        ObjectNode named = mapper.createObjectNode().put("CostCategoryArn", arn);
        assertEquals("2025-12-31T23:59:59Z", text(service.delete(named), "EffectiveEnd"));

        for (Executable refused : List.<Executable>of(() -> describe(arn, null), () -> service.delete(named),
                () -> service.update(update(arn, ALL)), () -> service.listResourceAssociations(named),
                () -> service.listTags(mapper.createObjectNode().put("ResourceArn", arn)))) {
            assertError("ResourceNotFoundException", refused);
        }
        assertEquals("2025-12-31T23:59:59Z", text(describe(arn, "2025-12-05T00:00:00Z"), "EffectiveEnd"));
        assertEquals(0, list(null).path("CostCategoryReferences").size());
        assertEquals(arn, text(list("2025-12-05T00:00:00Z").path("CostCategoryReferences").path(0), "CostCategoryArn"));

        // Another one of the name takes over the months it is made for.
        String next = text(service.create(request("Team", ALL, "2025-12-01T00:00:00Z")), "CostCategoryArn");
        assertError("ResourceNotFoundException", () -> describe(arn, "2025-12-05T00:00:00Z"));
        assertEquals(next, text(describe(next, "2025-12-05T00:00:00Z"), "CostCategoryArn"));
        assertEquals(1, stored.scanForAccount(ACCOUNT, key -> true).size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-01-02T00:00:00Z", "2026-01-01T00:00:00+01:00", "2026-02-01T00:00:00Z",
            "2024-12-01T00:00:00Z", "2026-13-01T00:00:00Z", "2026-01-01"})
    void onlyTheStartOfAMonthOfTheLastTwelveIsTaken(String start) {
        assertError("ValidationException", () -> service.create(request("Team", ALL, start)));
        assertEquals("2025-01-01T00:00:00Z",
                text(service.create(request("Team", ALL, "2025-01-01T00:00:00Z")), "EffectiveStart"));
    }

    @Test
    void aNameIsTakenOnceAndAnAccountHasFiftyCategories() {
        for (int i = 0; i < 50; i++) {
            service.create(request("C" + i, ALL, null));
        }
        assertError("ServiceQuotaExceededException", () -> service.create(request("c0", ALL, null)));
        String arn = text(list(null).path("CostCategoryReferences").path(0), "CostCategoryArn");
        assertEquals("C0", text(describe(arn, null), "Name"));
        service.delete(mapper.createObjectNode().put("CostCategoryArn", arn));
        assertError("ValidationException", () -> service.create(request("C1", ALL, null)));
        service.create(request("c1", ALL, null));

        ObjectNode page = mapper.createObjectNode().put("MaxResults", 30);
        JsonNode first = service.list(page);
        JsonNode second = service.list(page.put("NextToken", text(first, "NextToken")));
        assertEquals(List.of(30, 20), List.of(first.path("CostCategoryReferences").size(),
                second.path("CostCategoryReferences").size()));
        assertFalse(second.has("NextToken"));
        assertError("ValidationException", () -> service.list(mapper.createObjectNode().put("MaxResults", 101)));
        page.remove("NextToken");
        page.putArray("SupportedResourceTypes").add("billing:billingview");
        assertEquals(0, service.list(page).path("CostCategoryReferences").size());
    }

    @Test
    void theListNamesTheValuesOfTheRules() {
        String rules = """
                [{"Value": "A", "Rule": {"Tags": {"Key": "k", "Values": ["1"]}}},
                 {"Type": "INHERITED_VALUE", "InheritedValue": {"DimensionName": "LINKED_ACCOUNT_NAME"}},
                 {"Value": "B", "Rule": {"Tags": {"Key": "k", "Values": ["2"]}}},
                 {"Value": "A", "Rule": {"Tags": {"Key": "k", "Values": ["3"]}}}]""";
        service.create(request("Team", rules, null).put("DefaultValue", "rest"));

        JsonNode reference = list(null).path("CostCategoryReferences").path(0);
        assertEquals("[\"A\",\"B\",\"rest\"]", reference.path("Values").toString());
        assertEquals(4, reference.path("NumberOfRules").asInt());
        assertEquals("rest", text(reference, "DefaultValue"));
    }

    @Test
    void tagsAreKeptApartFromTheDefinition() {
        ObjectNode request = request("Team", ALL, null);
        request.putArray("ResourceTags").addObject().put("Key", " owner ").put("Value", "me");
        String arn = text(service.create(request), "CostCategoryArn");
        assertEquals(Map.of("owner", "me"), service.storedTags(arn));
        ObjectNode tag = mapper.createObjectNode().put("ResourceArn", arn);
        tag.putArray("ResourceTags").addObject().put("Key", "cost").put("Value", "1");
        service.tagResource(tag);
        service.update(update(arn, ALL));
        assertEquals(Map.of("owner", "me", "cost", "1"), service.storedTags(arn));
        ObjectNode untag = mapper.createObjectNode().put("ResourceArn", arn);
        untag.putArray("ResourceTagKeys").add("owner");
        service.untagResource(untag);
        assertEquals("[{\"Key\":\"cost\",\"Value\":\"1\"}]", service.listTags(untag).path("ResourceTags").toString());

        tag.withArrayProperty("ResourceTags").removeAll().addObject().put("Key", "aws:x").put("Value", "1");
        assertError("ValidationException", () -> service.tagResource(tag));
        assertEquals(Map.of(), service.storedTags(arn.replace(ACCOUNT, "444455556666")));
        assertFalse(describe(arn, null).has("tags"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "[]",
        "[{}]",
        "[{\"Value\": \"A\"}]",
        "[{\"Rule\": {\"Tags\": {\"Key\": \"k\", \"Values\": [\"1\"]}}}]",
        "[{\"Value\": \"A\", \"Rule\": {}}]",
        "[{\"Value\": \" A\", \"Rule\": {\"Tags\": {\"Key\": \"k\", \"Values\": [\"1\"]}}}]",
        "[{\"Value\": \"A\", \"Rule\": {\"Tags\": {\"Key\": \"k\"}}}]",
        "[{\"Value\": \"A\", \"Rule\": {\"Tags\": {\"Key\": \"k\", \"Values\": [\"1\"], \"MatchOptions\": [\"ABSENT\"]}}}]",
        "[{\"Value\": \"A\", \"Rule\": {\"Tags\": {\"Values\": [\"1\"]}}}]",
        "[{\"Value\": \"A\", \"Rule\": {\"Dimensions\": {\"Key\": \"OPERATION\", \"Values\": [\"1\"]}}}]",
        "[{\"Value\": \"A\", \"Rule\": {\"Dimensions\": {\"Key\": \"REGION\", \"Values\": [\"us\"], \"MatchOptions\": [\"STARTS_WITH\"]}}}]",
        "[{\"Value\": \"A\", \"Rule\": {\"CostCategories\": {\"Key\": \"k\", \"MatchOptions\": [\"ABSENT\"]}}}]",
        "[{\"Value\": \"A\", \"Rule\": {\"Not\": {\"Dimensions\": {\"Key\": \"AZ\", \"Values\": [\"1\"]}}}}]",
        "[{\"Value\": \"A\", \"Rule\": {\"Tags\": {\"Key\": \"k\", \"Values\": [\"1\"]}, \"Dimensions\": {\"Key\": \"REGION\", \"Values\": [\"1\"]}}}]",
        "[{\"Type\": \"INHERITED_VALUE\"}]",
        "[{\"Type\": \"INHERITED_VALUE\", \"InheritedValue\": {\"DimensionName\": \"TAG\"}}]",
        "[{\"Type\": \"INHERITED_VALUE\", \"InheritedValue\": {\"DimensionName\": \"LINKED_ACCOUNT_NAME\", \"DimensionKey\": \"k\"}}]",
        "[{\"Type\": \"INHERITED_VALUE\", \"Value\": \"A\", \"InheritedValue\": {\"DimensionName\": \"LINKED_ACCOUNT_NAME\"}}]"
    })
    void rulesThatAwsDoesNotHaveAreRefused(String rules) {
        assertError("ValidationException", () -> service.create(request("Team", rules, null)));
    }

    @Test
    void splitChargesAreKeptAndCheckedButMoveNoCosts() {
        String fixed = """
                [{"Source": "IT", "Targets": ["A", "B"], "Method": "FIXED",
                  "Parameters": [{"Type": "ALLOCATION_PERCENTAGES", "Values": ["%s", "%s"]}]}]""";
        String arn = text(service.create(split(fixed.formatted("70.5", "29.5"))), "CostCategoryArn");
        assertEquals(mapper.readTree(fixed.formatted("70.5", "29.5")), describe(arn, null).path("SplitChargeRules"));

        for (String refused : List.of(fixed.formatted("70", "29"), fixed.formatted("100", "0"),
                fixed.formatted("1e2", "0"), fixed.formatted("110", "-10"),
                "[{\"Source\": \"IT\", \"Targets\": [\"A\"], \"Method\": \"FIXED\"}]",
                fixed.formatted("70", "30").replace("FIXED", "EVEN"),
                "[{\"Source\": \"IT\", \"Targets\": [\"A\"], \"Method\": \"EVEN\"},"
                        + "{\"Source\": \"IT\", \"Targets\": [\"B\"], \"Method\": \"EVEN\"}]",
                "[{\"Source\": \"IT\", \"Targets\": [\"A\"], \"Method\": \"EVEN\"},"
                        + "{\"Source\": \"A\", \"Targets\": [\"B\"], \"Method\": \"PROPORTIONAL\"}]")) {
            assertError("ValidationException", () -> service.create(split(refused).put("Name", "Other")));
        }
    }

    @Test
    void theCurrentMonthMovesOn() {
        String arn = text(service.create(request("Team", ALL, null)), "CostCategoryArn");
        clock.advance(Duration.ofDays(31));
        service.update(update(arn, ALL).put("DefaultValue", "rest"));

        assertEquals("2026-02-01T00:00:00Z", text(describe(arn, null), "EffectiveStart"));
        assertEquals("2026-01-31T23:59:59Z", text(describe(arn, "2026-01-31T00:00:00Z"), "EffectiveEnd"));
    }

    private ObjectNode request(String name, String rules, String start) {
        ObjectNode request = mapper.createObjectNode().put("Name", name)
                .put("RuleVersion", "CostCategoryExpression.v1");
        request.set("Rules", mapper.readTree(rules));
        return start == null ? request : request.put("EffectiveStart", start);
    }

    private ObjectNode split(String splits) {
        ObjectNode request = request("Team", ALL, null);
        request.set("SplitChargeRules", mapper.readTree(splits));
        return request;
    }

    private ObjectNode update(String arn, String rules) {
        ObjectNode request = request("unused", rules, null).put("CostCategoryArn", arn);
        request.remove("Name");
        return request;
    }

    private JsonNode describe(String arn, String on) {
        ObjectNode request = mapper.createObjectNode().put("CostCategoryArn", arn);
        return service.describe(on == null ? request : request.put("EffectiveOn", on)).path("CostCategory");
    }

    private ObjectNode list(String on) {
        ObjectNode request = mapper.createObjectNode();
        return service.list(on == null ? request : request.put("EffectiveOn", on));
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asString();
    }

    private static void assertError(String code, Executable call) {
        assertEquals(code, assertThrows(AwsException.class, call).getErrorCode());
    }
}
