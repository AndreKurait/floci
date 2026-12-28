package io.floci.aws.services.cloudwatch.insights;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.services.cloudwatch.insights.model.InsightRule;
import io.floci.aws.services.cloudwatch.logs.LogEventsIngested;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Rules of the schemas that {@code stored-insight-rule-schemas} names: kept as they are, never evaluated. */
class CloudWatchStoredInsightRuleServiceTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "us-east-1";
    private static final String GROUP = "/example/service";
    private static final Instant NOW = Instant.parse("2026-01-01T00:01:00Z");
    /** Of a grammar Floci does not know. */
    private static final String STORED = """
            {"Schema": {"Name": "ExampleServiceRule", "Version": 2}, "Source": {"File": "requests.log"},
             "Contribution": {"Keys": ["Client"], "ValueOf": "Latency"}, "AggregateOn": "Sum"}""";
    private static final String EVALUATED = """
            {"Schema": {"Name": "CloudWatchLogRule", "Version": 1}, "LogGroupNames": ["/example/service"],
             "LogFormat": "JSON", "Contribution": {"Keys": ["$.client"], "Filters": []},
             "AggregateOn": "Count"}""";

    private final StorageBackend<String, InsightRule> backend = new InMemoryStorage<>();

    @Test
    void aRuleOfANamedSchemaIsStoredAndItsReportSaysThatItIsNotEvaluated() {
        CloudWatchInsightRulesService service = service(" ExampleServiceRule ");

        service.put("stored", STORED, null, false, Map.of("team", "a"), REGION);

        InsightRule rule = service.describe(null, null, REGION).items().getFirst();
        assertEquals(STORED, rule.definition());
        assertEquals("ENABLED", rule.state());
        assertEquals("ExampleServiceRule/2", InsightRuleEvaluation.schemaOf(rule.definition()));
        AwsException refused = assertThrows(AwsException.class, () -> report(service, "stored"));
        assertEquals("UnsupportedOperation", refused.getErrorCode());
        assertEquals("The rule stored is stored but not evaluated: Floci evaluates Count rules of JSON log events.",
                refused.getMessage());
    }

    /** Also once the setting is gone: a stored rule must not keep the others from counting. */
    @ParameterizedTest
    @ValueSource(strings = {"ExampleServiceRule", ""})
    void theOtherRulesOfTheRegionStillCount(String laterSetting) {
        CloudWatchInsightRulesService first = service("ExampleServiceRule");
        first.put("a-stored", STORED, null, false, Map.of(), REGION);
        first.put("evaluated", EVALUATED, null, false, Map.of(), REGION);
        CloudWatchInsightRulesService service = service(laterSetting);
        LogEvent event = new LogEvent();
        event.setTimestamp(NOW.minusSeconds(30).toEpochMilli());
        event.setMessage("{\"client\": \"alpha\"}");

        service.ingest(new LogEventsIngested(ACCOUNT, REGION, GROUP, "events", List.of(event)));

        assertEquals(1, report(service, "evaluated").aggregate());
        assertEquals(2, service.describe(null, null, REGION).items().size());
    }

    @Test
    void aRuleWithCountsCannotChangeToAStoredSchema() {
        CloudWatchInsightRulesService service = service("ExampleServiceRule");
        service.put("rule", EVALUATED, null, false, Map.of(), REGION);
        LogEvent event = new LogEvent();
        event.setTimestamp(NOW.minusSeconds(30).toEpochMilli());
        event.setMessage("{\"client\": \"alpha\"}");
        service.ingest(new LogEventsIngested(ACCOUNT, REGION, GROUP, "events", List.of(event)));

        assertThrows(AwsException.class, () -> service.put("rule", STORED, null, false, Map.of(), REGION));

        assertEquals(1, report(service, "rule").aggregate());
    }

    /** An empty report would say that nobody contributed. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "\"Count\" | \"Sum\"", "\"JSON\" | \"CLF\"", "LogGroupNames | LogGroupARNs", "$.client | $.client_name",
            "\"Filters\": [] | \"Filters\": [{\"Match\": \"$.client\", \"In\": [\"alpha\"]}]"})
    void aRuleOfTheDocumentedSyntaxThatIsNotEvaluatedIsStoredAndHasNoReport(String text, String replacement) {
        CloudWatchInsightRulesService service = service();
        String definition = EVALUATED.replace(text, replacement)
                .replace("\"Filters\"", "\"ValueOf\": \"$.bytes\", \"Filters\"");
        service.put("other", definition, null, false, Map.of(), REGION);
        service.put("transformed", EVALUATED, null, true, Map.of(), REGION);
        service.put("evaluated", EVALUATED, null, false, Map.of(), REGION);
        LogEvent event = new LogEvent();
        event.setTimestamp(NOW.minusSeconds(30).toEpochMilli());
        event.setMessage("{\"client\": \"alpha\"}");

        service.ingest(new LogEventsIngested(ACCOUNT, REGION, GROUP, "events", List.of(event)));

        assertEquals(1, report(service, "evaluated").aggregate());
        assertEquals("UnsupportedOperation",
                assertThrows(AwsException.class, () -> report(service, "other")).getErrorCode());
        assertEquals("UnsupportedOperation",
                assertThrows(AwsException.class, () -> report(service, "transformed")).getErrorCode());
        assertEquals(definition, service.find("other", REGION).orElseThrow().definition());
    }

    /** Earlier versions took names of all printable characters, and definitions without {@code Filters}. */
    @Test
    void aRuleOfAnEarlierVersionStillCountsAndCanBeChanged() {
        String definition = EVALUATED.replace(", \"Filters\": []", "");
        String stored = JacksonConfig.jsonMapper().createObjectNode().put("name", "a rule").put("arn", "arn")
                .put("definition", definition).put("state", "ENABLED").toString();
        backend.put(REGION + "::a rule", JacksonConfig.jsonMapper().readValue(stored, InsightRule.class));
        CloudWatchInsightRulesService service = service();
        LogEvent event = new LogEvent();
        event.setTimestamp(NOW.minusSeconds(30).toEpochMilli());
        event.setMessage("{\"client\": \"alpha\"}");

        service.ingest(new LogEventsIngested(ACCOUNT, REGION, GROUP, "events", List.of(event)));

        assertEquals(1, report(service, "a rule").aggregate());
        assertEquals(List.of(), service.setEnabled(List.of("a rule"), false, REGION));
        service.put("a rule", EVALUATED, null, false, Map.of(), REGION);
        assertEquals("DISABLED", service.find("a rule", REGION).orElseThrow().state());
        assertEquals(List.of(), service.delete(List.of("a rule"), REGION));
        assertEquals("INVALID_RULE_NAME", service.delete(List.of("a rule"), REGION).getFirst().code());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"Schema\": {\"Name\": \"AnotherRule\", \"Version\": 1}}",
            "{\"Schema\": {\"Name\": \"ExampleServiceRule\"}}",
            "{\"Schema\": \"ExampleServiceRule\"}",
            "{\"Schema\": {\"Name\": \"CloudWatchLogRule\", \"Version\": 1}, \"AggregateOn\": \"Sum\"}",
            "[]", "not JSON"})
    void everythingElseIsCheckedAsBefore(String definition) {
        CloudWatchInsightRulesService service = service("ExampleServiceRule", "CloudWatchLogRule");

        assertThrows(AwsException.class, () -> service.put("rule", definition, null, false, Map.of(), REGION));
    }

    @Test
    void noFurtherSchemaIsAcceptedByDefault() {
        CloudWatchInsightRulesService service = new CloudWatchInsightRulesService(backend,
                new RegionResolver(REGION, ACCOUNT));

        AwsException refused = assertThrows(AwsException.class,
                () -> service.put("rule", STORED, null, false, Map.of(), REGION));

        assertEquals("INVALID_RULE_BODY: The RuleBody could not be parsed.", refused.getMessage());
    }

    private CloudWatchInsightRulesService service(String... storedSchemas) {
        return new CloudWatchInsightRulesService(backend, new RegionResolver(REGION, ACCOUNT), NOW::toEpochMilli,
                List.of(storedSchemas), 2);
    }

    @Test
    void aRegionTakesAsManyRulesAsTheSettingSays() {
        CloudWatchInsightRulesService service = service();
        service.put("first", EVALUATED, null, false, Map.of(), REGION);
        service.put("second", EVALUATED, null, false, Map.of(), REGION);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.put("third", EVALUATED, null, false, Map.of(), REGION));

        assertEquals("TOTAL_RULES_EXCEEDED: Put would exceed the total rule limit of 2.", refused.getMessage());
        service.put("second", EVALUATED, "DISABLED", false, Map.of(), REGION);
        service.put("first", EVALUATED, null, false, Map.of(), "eu-west-1");
    }

    private static InsightRuleReport report(CloudWatchInsightRulesService service, String name) {
        return service.report(name, NOW.minusSeconds(60), NOW, 60, 10, "Sum", List.of(), REGION);
    }
}
