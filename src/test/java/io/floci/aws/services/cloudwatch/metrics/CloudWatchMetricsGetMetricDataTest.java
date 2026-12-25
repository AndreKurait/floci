package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class CloudWatchMetricsGetMetricDataTest {

    private static final String REGION = "us-east-1";
    private static final String NAMESPACE = "AWS/EC2";

    private CloudWatchMetricsService service;

    @BeforeEach
    void setUp() {
        service = new CloudWatchMetricsService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000")
        );
    }

    private MetricDatum datumAt(String name, double value, long epochSecond) {
        MetricDatum d = new MetricDatum();
        d.setMetricName(name);
        d.setValue(value);
        d.setTimestamp(epochSecond);
        return d;
    }

    private MetricDatum datumWithDimAt(String name, double value, long epochSecond,
                                        String dimName, String dimValue) {
        MetricDatum d = datumAt(name, value, epochSecond);
        d.setDimensions(List.of(new Dimension(dimName, dimValue)));
        return d;
    }

    private CloudWatchMetricsService.MetricDataQuery metricStatQuery(
            String id, String namespace, String metricName,
            List<Dimension> dims, int period, String stat) {
        CloudWatchMetricsService.MetricStat ms = new CloudWatchMetricsService.MetricStat(
                namespace, metricName, dims, period, stat, null);
        return new CloudWatchMetricsService.MetricDataQuery(id, ms, null, null, true);
    }

    // ──────────────────────────── Basic correctness ────────────────────────────

    @Test
    void getMetricDataReturnsSeededDataPoint() {
        long ts = Instant.now().getEpochSecond();
        service.putMetricData(NAMESPACE, List.of(
                datumWithDimAt("CPUUtilization", 75.5, ts, "InstanceId", "i-1234")
        ), REGION);

        List<CloudWatchMetricsService.MetricDataQuery> queries = List.of(
                metricStatQuery("m0", NAMESPACE, "CPUUtilization",
                        List.of(new Dimension("InstanceId", "i-1234")), 60, "Average")
        );

        Instant start = Instant.ofEpochSecond(ts - 60);
        Instant end = Instant.ofEpochSecond(ts + 60);
        List<CloudWatchMetricsService.MetricDataResult> results =
                service.getMetricData(queries, start, end, null, null, null, REGION).items();

        assertEquals(1, results.size());
        CloudWatchMetricsService.MetricDataResult r = results.getFirst();
        assertEquals("m0", r.id());
        assertEquals("CPUUtilization", r.label());
        assertEquals("Complete", r.statusCode());
        assertEquals(1, r.values().size());
        assertEquals(75.5, r.values().getFirst(), 0.001);
    }

    // ──────────────────────────── Percentiles ────────────────────────────

    @Test
    void getMetricDataReturnsThePercentileOfAPeriodsSamplesNotItsMaximum() {
        long ts = (Instant.now().getEpochSecond() / 60) * 60;
        List<MetricDatum> samples = new ArrayList<>();
        for (int value = 1; value <= 10; value++) {
            samples.add(datumAt("Latency", value, ts + value));
        }
        service.putMetricData(NAMESPACE, samples, REGION);

        List<CloudWatchMetricsService.MetricDataResult> results = service.getMetricData(List.of(
                metricStatQuery("p90", NAMESPACE, "Latency", List.of(), 60, "p90"),
                metricStatQuery("p50", NAMESPACE, "Latency", List.of(), 60, "p50"),
                metricStatQuery("p999", NAMESPACE, "Latency", List.of(), 60, "p99.9"),
                metricStatQuery("max", NAMESPACE, "Latency", List.of(), 60, "Maximum")),
                Instant.ofEpochSecond(ts), Instant.ofEpochSecond(ts + 60), null, null, null, REGION).items();

        assertEquals(List.of(9.0), results.get(0).values());
        assertEquals(List.of(Instant.ofEpochSecond(ts)), results.get(0).timestamps());
        assertEquals(List.of(5.0), results.get(1).values());
        assertEquals(List.of(10.0), results.get(2).values());
        assertEquals(List.of(10.0), results.get(3).values());
    }

    @Test
    void aWeightTooSmallToMoveADoubleSumStillCountsTowardsTheRank() {
        long ts = (Instant.now().getEpochSecond() / 60) * 60;
        service.putMetricData(NAMESPACE, List.of(
                weightedAt("Latency", 1, 1, ts), weightedAt("Latency", 2, 1e-17, ts + 1),
                weightedAt("Latency", 3, 1, ts + 2)), REGION);

        List<CloudWatchMetricsService.MetricDataResult> results = service.getMetricData(List.of(
                metricStatQuery("p50", NAMESPACE, "Latency", List.of(), 60, "p50")),
                Instant.ofEpochSecond(ts), Instant.ofEpochSecond(ts + 60), null, null, null, REGION).items();

        assertEquals(List.of(2.0), results.getFirst().values(),
                "half of a total weight just over 2 is just over 1, which the first sample does not reach");
    }

    private MetricDatum weightedAt(String name, double value, double weight, long epochSecond) {
        MetricDatum d = new MetricDatum();
        d.setMetricName(name);
        d.setTimestamp(epochSecond);
        d.setSampleCount(weight);
        d.setSum(value * weight);
        d.setMinimum(value);
        d.setMaximum(value);
        return d;
    }

    @Test
    void getMetricDataHasNoPercentileForAPeriodWhoseSamplesCannotBeRecovered() {
        long ts = (Instant.now().getEpochSecond() / 60) * 60;
        MetricDatum set = new MetricDatum();
        set.setMetricName("Latency");
        set.setTimestamp(ts);
        set.setSampleCount(4);
        set.setSum(20);
        set.setMinimum(2);
        set.setMaximum(8);
        service.putMetricData(NAMESPACE, List.of(set), REGION);

        List<CloudWatchMetricsService.MetricDataResult> results = service.getMetricData(List.of(
                metricStatQuery("p90", NAMESPACE, "Latency", List.of(), 60, "p90")),
                Instant.ofEpochSecond(ts), Instant.ofEpochSecond(ts + 60), null, null, null, REGION).items();

        assertEquals(1, results.size());
        assertTrue(results.getFirst().values().isEmpty(), "a statistic set has no percentile: " + results);
        assertEquals("Complete", results.getFirst().statusCode());
    }

    // ──────────────────────────── Multiple queries ────────────────────────────

    @Test
    void getMetricDataHandlesMultipleQueries() {
        long ts = Instant.now().getEpochSecond();
        service.putMetricData(NAMESPACE, List.of(
                datumWithDimAt("CPUUtilization", 50.0, ts, "InstanceId", "i-1234"),
                datumWithDimAt("NetworkIn", 1024.0, ts, "InstanceId", "i-1234")
        ), REGION);

        List<CloudWatchMetricsService.MetricDataQuery> queries = List.of(
                metricStatQuery("cpu", NAMESPACE, "CPUUtilization",
                        List.of(new Dimension("InstanceId", "i-1234")), 60, "Average"),
                metricStatQuery("net", NAMESPACE, "NetworkIn",
                        List.of(new Dimension("InstanceId", "i-1234")), 60, "Sum")
        );

        Instant start = Instant.ofEpochSecond(ts - 60);
        Instant end = Instant.ofEpochSecond(ts + 60);
        List<CloudWatchMetricsService.MetricDataResult> results =
                service.getMetricData(queries, start, end, null, null, null, REGION).items();

        assertEquals(2, results.size());
        assertEquals("cpu", results.get(0).id());
        assertEquals("net", results.get(1).id());
        assertEquals(50.0, results.get(0).values().getFirst(), 0.001);
        assertEquals(1024.0, results.get(1).values().getFirst(), 0.001);
    }

    // ──────────────────────────── Time range filtering ────────────────────────────

    @Test
    void getMetricDataFiltersOutsideTimeRange() {
        long oldTs = Instant.now().minusSeconds(7200).getEpochSecond();
        long newTs = Instant.now().getEpochSecond();

        service.putMetricData(NAMESPACE, List.of(
                datumAt("CPUUtilization", 90.0, oldTs),
                datumAt("CPUUtilization", 30.0, newTs)
        ), REGION);

        List<CloudWatchMetricsService.MetricDataQuery> queries = List.of(
                metricStatQuery("m0", NAMESPACE, "CPUUtilization", List.of(), 60, "Average")
        );

        // Only include the recent point
        Instant start = Instant.ofEpochSecond(newTs - 60);
        Instant end = Instant.ofEpochSecond(newTs + 60);
        List<CloudWatchMetricsService.MetricDataResult> results =
                service.getMetricData(queries, start, end, null, null, null, REGION).items();

        assertEquals(1, results.size());
        assertEquals(1, results.getFirst().values().size());
        assertEquals(30.0, results.getFirst().values().getFirst(), 0.001);
    }

    // ──────────────────────────── Empty results ────────────────────────────

    /** As in the CLI reference's example, where hours from 23:18 on give datapoints of 23:18, 00:18 and so on. */
    @ParameterizedTest
    @ValueSource(strings = {"2026-04-08T23:18:00Z", "2026-04-08T23:18:40Z"})
    void periodsBeginAtTheWholeMinuteOfTheStartTime(String start) {
        long minute = Instant.parse("2026-04-08T23:18:00Z").getEpochSecond();
        service.putMetricData(NAMESPACE, List.of(datumAt("Calls", 1, minute), datumAt("Calls", 2, minute + 3599),
                datumAt("Calls", 4, minute + 3600), datumAt("Calls", 8, minute + 9000)), REGION);
        Instant from = Instant.parse(start);
        Instant to = Instant.ofEpochSecond(minute + 3 * 3600);

        List<CloudWatchMetricsService.Datapoint> points = service.getMetricStatistics(NAMESPACE, "Calls", List.of(),
                from, to, 3600, List.of("Sum"), null, REGION);
        CloudWatchMetricsService.MetricDataResult filled = service.getMetricData(List.of(
                metricStatQuery("none", NAMESPACE, "Errors", List.of(), 3600, "Sum"),
                metricStatQuery("calls", NAMESPACE, "Calls", List.of(), 3600, "Sum"),
                new CloudWatchMetricsService.MetricDataQuery("sum", null, "FILL(none, 0) + calls", null, true)),
                from, to, null, null, null, REGION).items().getLast();

        Map<Long, Double> sums = Map.of(minute, 3.0, minute + 3600, 4.0, minute + 7200, 8.0);
        assertEquals(sums, points.stream().collect(Collectors.toMap(point -> point.timestamp().getEpochSecond(),
                CloudWatchMetricsService.Datapoint::sum)));
        assertEquals(sums, IntStream.range(0, filled.values().size()).boxed().collect(Collectors.toMap(
                index -> filled.timestamps().get(index).getEpochSecond(), filled.values()::get)));
    }

    @Test
    void getMetricDataReturnsEmptyWhenNoMatchingData() {
        List<CloudWatchMetricsService.MetricDataQuery> queries = List.of(
                metricStatQuery("m0", NAMESPACE, "CPUUtilization", List.of(), 60, "Average")
        );

        Instant start = Instant.now().minusSeconds(300);
        Instant end = Instant.now();
        List<CloudWatchMetricsService.MetricDataResult> results =
                service.getMetricData(queries, start, end, null, null, null, REGION).items();

        assertEquals(1, results.size());
        assertTrue(results.getFirst().timestamps().isEmpty());
        assertTrue(results.getFirst().values().isEmpty());
        assertEquals("Complete", results.getFirst().statusCode());
    }

    // ──────────────────────────── ReturnData=false ────────────────────────────

    @Test
    void getMetricDataSkipsQueriesWithReturnDataFalse() {
        long ts = Instant.now().getEpochSecond();
        service.putMetricData(NAMESPACE, List.of(
                datumAt("CPUUtilization", 55.0, ts)
        ), REGION);

        CloudWatchMetricsService.MetricStat ms = new CloudWatchMetricsService.MetricStat(
                NAMESPACE, "CPUUtilization", List.of(), 60, "Average", null);
        CloudWatchMetricsService.MetricDataQuery query =
                new CloudWatchMetricsService.MetricDataQuery("m0", ms, null, null, false);

        List<CloudWatchMetricsService.MetricDataResult> results =
                service.getMetricData(List.of(query),
                        Instant.ofEpochSecond(ts - 60), Instant.ofEpochSecond(ts + 60),
                        null, null, null, REGION).items();

        assertTrue(results.isEmpty());
    }

    // ──────────────────────────── Stat variants ────────────────────────────

    @Test
    void getMetricDataResolvesSumStat() {
        long ts = Instant.now().getEpochSecond();
        // Put two datums in the same period bucket — their sum should aggregate
        service.putMetricData(NAMESPACE, List.of(
                datumAt("RequestCount", 10.0, ts),
                datumAt("RequestCount", 20.0, ts)
        ), REGION);

        List<CloudWatchMetricsService.MetricDataQuery> queries = List.of(
                metricStatQuery("m0", NAMESPACE, "RequestCount", List.of(), 60, "Sum")
        );

        Instant start = Instant.ofEpochSecond(ts - 60);
        Instant end = Instant.ofEpochSecond(ts + 60);
        List<CloudWatchMetricsService.MetricDataResult> results =
                service.getMetricData(queries, start, end, null, null, null, REGION).items();

        assertEquals(1, results.size());
        assertEquals(1, results.getFirst().values().size());
        assertEquals(30.0, results.getFirst().values().getFirst(), 0.001);
    }

    @Test
    void getMetricDataResolvesMaximumStat() {
        long ts = Instant.now().getEpochSecond();
        service.putMetricData(NAMESPACE, List.of(
                datumAt("Latency", 5.0, ts),
                datumAt("Latency", 99.0, ts)
        ), REGION);

        List<CloudWatchMetricsService.MetricDataQuery> queries = List.of(
                metricStatQuery("m0", NAMESPACE, "Latency", List.of(), 60, "Maximum")
        );

        Instant start = Instant.ofEpochSecond(ts - 60);
        Instant end = Instant.ofEpochSecond(ts + 60);
        List<CloudWatchMetricsService.MetricDataResult> results =
                service.getMetricData(queries, start, end, null, null, null, REGION).items();

        assertEquals(99.0, results.getFirst().values().getFirst(), 0.001);
    }

    // ──────────────────────────── Label ────────────────────────────

    @Test
    void getMetricDataUsesMetricNameAsDefaultLabel() {
        long ts = Instant.now().getEpochSecond();
        service.putMetricData(NAMESPACE, List.of(datumAt("CPUUtilization", 50.0, ts)), REGION);

        List<CloudWatchMetricsService.MetricDataQuery> queries = List.of(
                metricStatQuery("m0", NAMESPACE, "CPUUtilization", List.of(), 60, "Average")
        );

        List<CloudWatchMetricsService.MetricDataResult> results =
                service.getMetricData(queries,
                        Instant.ofEpochSecond(ts - 60), Instant.ofEpochSecond(ts + 60),
                        null, null, null, REGION).items();

        assertEquals("CPUUtilization", results.getFirst().label());
    }

    @Test
    void getMetricDataUsesCustomLabel() {
        long ts = Instant.now().getEpochSecond();
        service.putMetricData(NAMESPACE, List.of(datumAt("CPUUtilization", 50.0, ts)), REGION);

        CloudWatchMetricsService.MetricStat ms = new CloudWatchMetricsService.MetricStat(
                NAMESPACE, "CPUUtilization", List.of(), 60, "Average", null);
        CloudWatchMetricsService.MetricDataQuery query =
                new CloudWatchMetricsService.MetricDataQuery("m0", ms, null, "My CPU", true);

        List<CloudWatchMetricsService.MetricDataResult> results =
                service.getMetricData(List.of(query),
                        Instant.ofEpochSecond(ts - 60), Instant.ofEpochSecond(ts + 60),
                        null, null, null, REGION).items();

        assertEquals("My CPU", results.getFirst().label());
    }
}
