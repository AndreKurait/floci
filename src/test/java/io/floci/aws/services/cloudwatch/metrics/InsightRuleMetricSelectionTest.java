package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudwatch.logs.LogEventsIngested;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import io.floci.aws.services.cloudwatch.metrics.InsightRuleReportService.Report;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class InsightRuleMetricSelectionTest {
    /** Each period of the metric math function has the contributors of its own minutes; one without any has 0. */
    @Test
    void aMetricOfARuleHasOneValuePerPeriod() {
        Instant start = Instant.parse("2026-01-01T00:02:00Z");
        String region = "us-east-1";
        InsightRuleService service = InsightRuleReports.service(new InMemoryStorage<>(), "111122223333",
                start.plusSeconds(900));
        LogInsightRules rules = new LogInsightRules(service, null);
        String definition = "{\"Schema\":{\"Name\":\"CloudWatchLogRule\",\"Version\":1},"
                + "\"LogGroupNames\":[\"/example/metric\"],\"LogFormat\":\"JSON\","
                + "\"Contribution\":{\"Keys\":[\"$.client\"],\"Filters\":[]},\"AggregateOn\":\"Count\"}";
        service.put("rule", null, definition, false, Map.of(), region);
        service.put("stored", null, definition, true, Map.of(), region);
        service.ingest(new LogEventsIngested("111122223333", region, "/example/metric", "events", List.of(
                event(start.minusSeconds(1), "before"), event(start, "alpha"), event(start.plusSeconds(299), "beta"),
                event(start.plusSeconds(290), "beta"), event(start.plusSeconds(600), "alpha"))));

        assertEquals(Map.of(start, 2.0, start.plusSeconds(300), 0.0, start.plusSeconds(600), 1.0),
                rules.metric("rule", "UniqueContributors", start, start.plusSeconds(900), 300, region));
        assertEquals(Map.of(start, 2.0, start.plusSeconds(600), 1.0),
                rules.metric("rule", "MaxContributorValue", start, start.plusSeconds(900), 300, region));
        for (String withoutValues : List.of("stored", "absent")) {
            assertEquals(Map.of(), rules.metric(withoutValues, "SampleCount", start,
                    start.plusSeconds(900), 300, region));
        }
    }

    private static LogEvent event(Instant time, String client) {
        LogEvent event = new LogEvent();
        event.setTimestamp(time.toEpochMilli());
        event.setMessage("{\"client\":\"" + client + "\"}");
        return event;
    }

    @Test
    void omittedEmptyAndExplicitMetricsNeverInventUnrequestedStatistics() {
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        InsightRuleService service = InsightRuleReports.service(new InMemoryStorage<>(), "111122223333",
                start.plusSeconds(120));
        service.put("selection", "ENABLED", "{\"Schema\":{\"Name\":\"CloudWatchLogRule\",\"Version\":1},"
                + "\"LogGroupNames\":[\"/example/selection\"],\"LogFormat\":\"JSON\","
                + "\"Contribution\":{\"Keys\":[\"$.client\"],\"Filters\":[]},\"AggregateOn\":\"Count\"}",
                false, Map.of(), "us-east-1");
        LogEvent event = new LogEvent();
        event.setTimestamp(start.plusSeconds(1).toEpochMilli());
        event.setMessage("{\"client\":\"alpha\"}");
        service.ingest(new LogEventsIngested("111122223333", "us-east-1", "/example/selection", "events",
                List.of(event)));
        Report omitted = InsightRuleReports.report(service, "selection", start, start.plusSeconds(120), 60,
                100, "Sum", List.of(), "us-east-1");
        Report empty = InsightRuleReports.report(service, "selection", start, start.plusSeconds(120), 60,
                100, "Sum", List.of(), "us-east-1");
        assertEquals(1, omitted.aggregateValue());
        assertEquals(1, omitted.uniqueCount());
        assertEquals(List.of("alpha"), omitted.contributors().getFirst().keys());
        assertTrue(omitted.metricDatapoints() == null);
        assertEquals(omitted, empty);
        for (String metric : List.of("UniqueContributors", "MaxContributorValue", "SampleCount", "Sum",
                "Minimum", "Maximum", "Average")) {
            Report selected = InsightRuleReports.report(service, "selection", start, start.plusSeconds(120), 60,
                    100, "Sum", List.of(metric), "us-east-1");
            assertEquals(omitted.keyLabels(), selected.keyLabels());
            assertEquals(omitted.aggregateValue(), selected.aggregateValue());
            assertEquals(omitted.uniqueCount(), selected.uniqueCount());
            assertEquals(omitted.contributors(), selected.contributors());
            assertEquals(Map.of(metric, 1.0), selected.metricDatapoints().getFirst().statistics());
            assertTrue(selected.metricDatapoints().stream()
                    .allMatch(point -> point.statistics().keySet().equals(Set.of(metric))));
        }
        assertEquals(omitted, InsightRuleReports.report(service, "selection", start, start.plusSeconds(120), 60,
                100, "Sum", List.of(), "us-east-1"));
    }
}
