package io.floci.aws.services.cloudwatch.insights;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.services.cloudwatch.insights.model.InsightRule;
import io.floci.aws.services.cloudwatch.logs.LogEventsIngested;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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
             "LogFormat": "JSON", "Contribution": {"Keys": ["$.client"]}, "AggregateOn": "Count"}""";

    private final StorageBackend<String, InsightRule> backend = new InMemoryStorage<>();

    @Test
    void aRuleOfANamedSchemaIsStoredAndItsReportSaysThatItIsNotEvaluated() {
        CloudWatchInsightRulesService service = service(" ExampleServiceRule ");

        service.put("stored", STORED, null, false, Map.of("team", "a"), REGION);

        InsightRule rule = service.describe(null, null, REGION).items().getFirst();
        assertEquals(STORED, rule.definition());
        assertEquals("ENABLED", rule.state());
        assertEquals("ExampleServiceRule/2", InsightRuleDefinition.schemaOf(rule.definition()));
        AwsException refused = assertThrows(AwsException.class, () -> report(service, "stored"));
        assertEquals("UnsupportedOperation", refused.getErrorCode());
        assertEquals("Rules of the schema ExampleServiceRule/2 are stored but not evaluated.", refused.getMessage());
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

        assertEquals("Schema must name CloudWatchLogRule version 1.", refused.getMessage());
    }

    private CloudWatchInsightRulesService service(String... storedSchemas) {
        return new CloudWatchInsightRulesService(backend, new RegionResolver(REGION, ACCOUNT), NOW::toEpochMilli,
                List.of(storedSchemas));
    }

    private static InsightRuleReport report(CloudWatchInsightRulesService service, String name) {
        return service.report(name, NOW.minusSeconds(60), NOW, 60, 10, "Sum", List.of(), REGION);
    }
}
