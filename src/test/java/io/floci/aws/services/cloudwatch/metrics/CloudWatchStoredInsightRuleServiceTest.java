package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.services.cloudwatch.logs.LogEventsIngested;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import io.floci.aws.services.cloudwatch.metrics.InsightRuleReportService.Report;
import io.floci.aws.services.cloudwatch.metrics.model.InsightRule;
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
        InsightRuleService service = service(" ExampleServiceRule ");

        service.put("stored", null, STORED, false, Map.of("team", "a"), REGION);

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
        InsightRuleService first = service("ExampleServiceRule");
        first.put("a-stored", null, STORED, false, Map.of(), REGION);
        first.put("evaluated", null, EVALUATED, false, Map.of(), REGION);
        InsightRuleService service = service(laterSetting);
        LogEvent event = new LogEvent();
        event.setTimestamp(NOW.minusSeconds(30).toEpochMilli());
        event.setMessage("{\"client\": \"alpha\"}");

        service.ingest(new LogEventsIngested(ACCOUNT, REGION, GROUP, "events", List.of(event)));

        assertEquals(1, report(service, "evaluated").aggregateValue());
        assertEquals(2, service.describe(null, null, REGION).items().size());
    }

    @Test
    void aRuleWithCountsCannotChangeToAStoredSchema() {
        InsightRuleService service = service("ExampleServiceRule");
        service.put("rule", null, EVALUATED, false, Map.of(), REGION);
        LogEvent event = new LogEvent();
        event.setTimestamp(NOW.minusSeconds(30).toEpochMilli());
        event.setMessage("{\"client\": \"alpha\"}");
        service.ingest(new LogEventsIngested(ACCOUNT, REGION, GROUP, "events", List.of(event)));

        assertThrows(AwsException.class, () -> service.put("rule", null, STORED, false, Map.of(), REGION));

        assertEquals(1, report(service, "rule").aggregateValue());
    }

    /** An empty report would say that nobody contributed. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "\"Count\" | \"Sum\"", "\"JSON\" | \"CLF\"", "LogGroupNames | LogGroupARNs", "$.client | $.client_name"})
    void aRuleOfTheDocumentedSyntaxThatIsNotEvaluatedIsStoredAndHasNoReport(String text, String replacement) {
        InsightRuleService service = service();
        String definition = EVALUATED.replace(text, replacement)
                .replace("\"Filters\"", "\"ValueOf\": \"$.bytes\", \"Filters\"");
        service.put("other", null, definition, false, Map.of(), REGION);
        service.put("transformed", null, EVALUATED, true, Map.of(), REGION);
        service.put("evaluated", null, EVALUATED, false, Map.of(), REGION);
        LogEvent event = new LogEvent();
        event.setTimestamp(NOW.minusSeconds(30).toEpochMilli());
        event.setMessage("{\"client\": \"alpha\"}");

        service.ingest(new LogEventsIngested(ACCOUNT, REGION, GROUP, "events", List.of(event)));

        assertEquals(1, report(service, "evaluated").aggregateValue());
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
        backend.put(ACCOUNT + "/" + REGION + "::a rule",
                JacksonConfig.jsonMapper().readValue(stored, InsightRule.class));
        InsightRuleService service = service();
        LogEvent event = new LogEvent();
        event.setTimestamp(NOW.minusSeconds(30).toEpochMilli());
        event.setMessage("{\"client\": \"alpha\"}");

        service.ingest(new LogEventsIngested(ACCOUNT, REGION, GROUP, "events", List.of(event)));

        assertEquals(1, report(service, "a rule").aggregateValue());
        assertEquals(List.of(), service.setEnabled(List.of("a rule"), false, REGION));
        service.put("a rule", null, EVALUATED, false, Map.of(), REGION);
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
        InsightRuleService service = service("ExampleServiceRule", "CloudWatchLogRule");

        assertThrows(AwsException.class, () -> service.put("rule", null, definition, false, Map.of(), REGION));
    }

    @Test
    void noFurtherSchemaIsAcceptedByDefault() {
        InsightRuleService service = InsightRuleReports.service(backend, ACCOUNT, NOW);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.put("rule", null, STORED, false, Map.of(), REGION));

        assertEquals("INVALID_RULE_BODY: The RuleBody could not be parsed.", refused.getMessage());
    }

    private InsightRuleService service(String... storedSchemas) {
        return InsightRuleReports.service(backend, ACCOUNT, NOW::toEpochMilli, List.of(storedSchemas), 3);
    }

    @Test
    void aRegionTakesAsManyRulesAsTheSettingSays() {
        InsightRuleService service = service();
        for (String name : List.of("first", "second", "third")) {
            service.put(name, null, EVALUATED, false, Map.of(), REGION);
        }

        AwsException refused = assertThrows(AwsException.class,
                () -> service.put("fourth", null, EVALUATED, false, Map.of(), REGION));

        assertEquals("TOTAL_RULES_EXCEEDED: Put would exceed the total rule limit of 3.", refused.getMessage());
        service.put("second", "DISABLED", EVALUATED, false, Map.of(), REGION);
        service.put("first", null, EVALUATED, false, Map.of(), "eu-west-1");
    }

    private static Report report(InsightRuleService service, String name) {
        return InsightRuleReports.report(service, name, NOW.minusSeconds(60), NOW, 60, 10, "Sum", List.of(), REGION);
    }
}
