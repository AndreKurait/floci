package io.floci.aws.services.cloudwatch.insights;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudwatch.logs.LogEventsIngested;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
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
        CloudWatchInsightRulesService service = new CloudWatchInsightRulesService(new InMemoryStorage<>(),
                new RegionResolver(region, "111122223333"), () -> start.plusSeconds(900).toEpochMilli());
        String definition = "{\"Schema\":{\"Name\":\"CloudWatchLogRule\",\"Version\":1},"
                + "\"LogGroupNames\":[\"/example/metric\"],\"LogFormat\":\"JSON\","
                + "\"Contribution\":{\"Keys\":[\"$.client\"],\"Filters\":[]},\"AggregateOn\":\"Count\"}";
        service.put("rule", definition, null, false, Map.of(), region);
        service.put("stored", definition, null, true, Map.of(), region);
        service.ingest(new LogEventsIngested("111122223333", region, "/example/metric", "events", List.of(
                event(start.minusSeconds(1), "before"), event(start, "alpha"), event(start.plusSeconds(299), "beta"),
                event(start.plusSeconds(290), "beta"), event(start.plusSeconds(600), "alpha"))));

        assertEquals(Map.of(start, 2.0, start.plusSeconds(300), 0.0, start.plusSeconds(600), 1.0),
                service.insightRuleMetric("rule", "UniqueContributors", start, start.plusSeconds(900), 300, region));
        assertEquals(Map.of(start, 2.0, start.plusSeconds(600), 1.0),
                service.insightRuleMetric("rule", "MaxContributorValue", start, start.plusSeconds(900), 300, region));
        for (String withoutValues : List.of("stored", "absent")) {
            assertEquals(Map.of(), service.insightRuleMetric(withoutValues, "SampleCount", start,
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
        CloudWatchInsightRulesService service = new CloudWatchInsightRulesService(new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "111122223333"), () -> start.plusSeconds(120).toEpochMilli());
        service.put("selection", "{\"Schema\":{\"Name\":\"CloudWatchLogRule\",\"Version\":1},"
                + "\"LogGroupNames\":[\"/example/selection\"],\"LogFormat\":\"JSON\","
                + "\"Contribution\":{\"Keys\":[\"$.client\"],\"Filters\":[]},\"AggregateOn\":\"Count\"}",
                "ENABLED", false, Map.of(), "us-east-1");
        LogEvent event = new LogEvent();
        event.setTimestamp(start.plusSeconds(1).toEpochMilli());
        event.setMessage("{\"client\":\"alpha\"}");
        service.ingest(new LogEventsIngested("111122223333", "us-east-1", "/example/selection", "events",
                List.of(event)));
        InsightRuleReport omitted = service.report("selection", start, start.plusSeconds(120), 60,
                100, "Sum", null, "us-east-1");
        InsightRuleReport empty = service.report("selection", start, start.plusSeconds(120), 60,
                100, "Sum", List.of(), "us-east-1");
        assertEquals(1, omitted.aggregate());
        assertEquals(1, omitted.unique());
        assertEquals(List.of("alpha"), omitted.contributors().getFirst().keys());
        assertTrue(omitted.metrics().isEmpty());
        assertEquals(omitted, empty);
        for (String metric : List.of("UniqueContributors", "MaxContributorValue", "SampleCount", "Sum",
                "Minimum", "Maximum", "Average")) {
            InsightRuleReport selected = service.report("selection", start, start.plusSeconds(120), 60,
                    100, "Sum", List.of(metric), "us-east-1");
            assertEquals(omitted.labels(), selected.labels());
            assertEquals(omitted.aggregate(), selected.aggregate());
            assertEquals(omitted.unique(), selected.unique());
            assertEquals(omitted.contributors(), selected.contributors());
            assertEquals(Map.of(metric, 1.0), selected.metrics().getFirst().values());
            assertTrue(selected.metrics().stream().allMatch(point -> point.values().keySet().equals(Set.of(metric))));
        }
        assertEquals(omitted, service.report("selection", start, start.plusSeconds(120), 60,
                100, "Sum", null, "us-east-1"));
    }
}
