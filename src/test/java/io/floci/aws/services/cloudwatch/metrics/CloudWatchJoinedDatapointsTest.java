package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.testing.MutableClock;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Datapoints of a metric in one hour share an entry once they are five minutes old, and no answer changes by it. */
class CloudWatchJoinedDatapointsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "111122223333";
    private static final List<Dimension> DIMENSIONS = List.of(new Dimension("Service", "orders"));
    private static final List<String> STATISTICS =
            List.of("SampleCount", "Average", "Sum", "Minimum", "Maximum", "p0", "p50", "p99.5", "p100");

    // It starts at the full hour.
    private final MutableClock clock = new MutableClock();
    private final StorageBackend<String, MetricDatum> store = new InMemoryStorage<>();
    private final CloudWatchMetricsService service = service(store);

    /** Three hours of single values, batches with counts and statistic sets, one a second at most, in two units. */
    @Test
    void everyPeriodStatisticAndPercentileStaysWhatItWas() {
        Random random = new Random(20261225);
        Instant start = clock.instant();
        clock.advance(Duration.ofHours(3));
        for (int offset : random.ints(0, 10_800).distinct().limit(1_500).toArray()) {
            long second = start.getEpochSecond() + offset;
            String unit = random.nextInt(10) == 0 ? "Seconds" : "Milliseconds";
            put("Latency", unit, second, random.nextBoolean() ? value(random) : batch(random));
            put("Size", "Bytes", second, random.nextInt(4) == 0 ? statisticSet(random) : value(random));
        }
        Map<String, List<Datapoint>> before = answers(start);
        long settled = clock.instant().minus(Duration.ofMinutes(5)).getEpochSecond();
        long youngest = store.scan(key -> true).stream().filter(datum -> datum.getTimestamp() >= settled).count();

        service.joinSettledDatapoints();

        // For each hour two units of one metric and the one of the other, and those of the last five minutes.
        assertTrue(youngest > 0);
        assertEquals(9 + youngest, store.keys().size());
        assertEquals(before, answers(start));

        clock.advance(Duration.ofMinutes(6));
        service.joinSettledDatapoints();
        assertEquals(9, store.keys().size());
        assertEquals(before, answers(start));
    }

    /** Those of the two metrics for periods from a second to three hours, over all of the time and over a part of it. */
    private Map<String, List<Datapoint>> answers(Instant start) {
        Map<String, List<Datapoint>> answers = new LinkedHashMap<>();
        for (String metric : List.of("Latency", "Size")) {
            for (int period : new int[] {1, 10, 60, 300, 3_600, 10_800}) {
                for (String unit : new String[] {null, "Milliseconds"}) {
                    for (long[] part : new long[][] {{0, 10_800}, {1_033, 9_001}, {3_599, 3_600}, {7_230, 7_231}}) {
                        List<Datapoint> points = service.getMetricStatistics("Shop", metric, DIMENSIONS,
                                start.plusSeconds(part[0]), start.plusSeconds(part[1]), period, STATISTICS, unit,
                                REGION);
                        answers.put(metric + " " + period + " " + unit + " " + part[0], points);
                    }
                }
            }
        }
        assertFalse(answers.values().stream().allMatch(List::isEmpty));
        return answers;
    }

    @Test
    void laterDatapointsOfTheHourJoinTheSameEntry() {
        service.joins = Runnable::run;
        long start = clock.instant().getEpochSecond();
        for (int minute = 0; minute < 60; minute++) {
            put("Orders", "Count", 0, MetricDatum.of("", "", minute, List.of(), 0));
            clock.advance(Duration.ofMinutes(1));
        }

        // Writes alone keep it at one entry, and one each for what came since the last time.
        assertTrue(store.keys().size() <= 11, store.keys().size() + " entries");
        Datapoint hour = service.getMetricStatistics("Shop", "Orders", DIMENSIONS, Instant.ofEpochSecond(start),
                clock.instant(), 3_600, List.of("Sum"), null, REGION).getFirst();
        assertEquals(60, hour.sampleCount());
        assertEquals(59 * 60 / 2, hour.sum());
    }

    @Test
    void aRepeatedPublicationReplacesItsDatapointWhileThatIsYoung() {
        MetricDatum datum = MetricDatum.of("Orders", "Count", 5, DIMENSIONS, clock.instant().getEpochSecond());
        service.publishMetricForAccount(ACCOUNT, "Shop", datum, REGION, "first");
        service.publishMetricForAccount(ACCOUNT, "Shop", datum, REGION, "second");
        service.joinSettledDatapoints();
        service.publishMetricForAccount(ACCOUNT, "Shop", datum, REGION, "first");

        assertEquals(2, store.keys().size());
    }

    @Test
    void anEntryIsTheSameAfterItWasWrittenAndRead() throws Exception {
        Random random = new Random(1);
        List<MetricDatum> datums = new ArrayList<>();
        for (int second = 0; second < 50; second++) {
            MetricDatum datum = second % 2 == 0 ? statisticSet(random) : batch(random);
            datum.setTimestamp(1_000 + second);
            datums.add(datum);
        }
        MetricDatum joined = MetricValues.joined(datums);

        MetricDatum read = JacksonConfig.jsonMapper().readValue(
                JacksonConfig.jsonMapper().writeValueAsString(joined), MetricDatum.class);

        assertEquals(statistics(datums), statistics(List.of(joined)));
        assertEquals(statistics(datums), statistics(List.of(read)));
    }

    private static List<List<Double>> statistics(List<MetricDatum> datums) {
        return datums.stream().flatMap(MetricValues::expand).map(sample -> List.of((double) sample.getTimestamp(),
                sample.getSampleCount(), sample.getSum(), sample.getMinimum(), sample.getMaximum())).toList();
    }

    @Test
    void eachAccountHasItsOwnEntryAndAResetLeavesNothingToJoin() {
        AccountAwareStorageBackend<MetricDatum> accounts = AccountAwareStorageBackend.inMemory("000000000000");
        CloudWatchMetricsService shared = service(accounts);
        // The write after the join is due again, and its own join in the background could come before the reset.
        shared.joins = join -> { };
        long now = clock.instant().getEpochSecond();
        for (String account : List.of(ACCOUNT, "444455556666")) {
            for (int second = 0; second < 3; second++) {
                shared.putMetricDataForAccount(account, "Shop",
                        List.of(MetricDatum.of("Orders", "Count", 1, DIMENSIONS, now + second)), REGION);
            }
        }
        clock.advance(Duration.ofMinutes(6));
        shared.joinSettledDatapoints();
        assertEquals(1, accounts.keysForAccount(ACCOUNT).size());
        assertEquals(1, accounts.keysForAccount("444455556666").size());

        shared.putMetricDataForAccount(ACCOUNT, "Shop",
                List.of(MetricDatum.of("Orders", "Count", 1, DIMENSIONS, now)), REGION);
        shared.beforeReset();
        shared.joinSettledDatapoints();
        assertEquals(2, accounts.keysForAccount(ACCOUNT).size());
    }

    /** A store on a disk syncs each batch, so there cannot be one for each metric. */
    @Test
    @SuppressWarnings("unchecked")
    void manyMetricsOfManyAccountsAreJoinedInOneBatch() {
        StorageBackend<String, MetricDatum> disk = mock(StorageBackend.class, delegatesTo(store));
        CloudWatchMetricsService shared = service(new AccountAwareStorageBackend<>(disk, null, "000000000000"));
        putThreeOfEachMetric(shared);

        shared.joinSettledDatapoints();

        verify(disk, times(1)).apply(any());
        assertEquals(600, store.keys().size());
    }

    /** A batch copies all datapoints in memory, and every publication waits for that: half a second for a million. */
    @Test
    void inMemoryTheOthersAreNeitherCopiedNorReadToJoinOrToDropSome() {
        InMemoryStorage<String, MetricDatum> memory = spy(new InMemoryStorage<>());
        CloudWatchMetricsService shared = service(new AccountAwareStorageBackend<>(memory, null, "000000000000"));
        putThreeOfEachMetric(shared);

        shared.joinSettledDatapoints();
        assertEquals(600, memory.keys().size());
        shared.deleteOldestMetricData("Shop", 20);

        assertEquals(20 * 18, memory.keys().size());
        verify(memory, never()).apply(any());

        clock.advance(Duration.ofHours(1));
        shared.putMetricDataForAccount(ACCOUNT, "Shop",
                List.of(MetricDatum.of("Orders", "Count", 1, DIMENSIONS, clock.instant().getEpochSecond())), REGION);
        clearInvocations(memory);
        shared.deleteMetricDataBefore("Shop", clock.instant());
        verify(memory, never()).keys();
        assertEquals(1, memory.keys().size());
    }

    /** Of 600 metrics in 20 accounts, all of them old enough to be joined. */
    private void putThreeOfEachMetric(CloudWatchMetricsService shared) {
        for (int metric = 0; metric < 600; metric++) {
            String account = "%012d".formatted(metric % 20);
            for (int second = 0; second < 3; second++) {
                shared.putMetricDataForAccount(account, "Shop", List.of(MetricDatum.of("Metric" + metric, "Count", 1,
                        DIMENSIONS, clock.instant().getEpochSecond() + second)), REGION);
            }
        }
        clock.advance(Duration.ofMinutes(6));
    }

    /** As in a store that somebody has changed by hand. */
    @Test
    void aRecordThatCannotBeJoinedKeepsNoOtherMetricFromIt() {
        long now = clock.instant().getEpochSecond();
        for (String metric : List.of("NoDimensions", "NoWeights", "Orders")) {
            put(metric, "Count", now, value(new Random(1)));
            put(metric, "Count", now + 1, value(new Random(2)));
        }
        store.scan(key -> key.contains("NoDimensions")).forEach(datum -> datum.setDimensions(null));
        store.scan(key -> key.contains("NoWeights")).forEach(datum -> datum.setSampleValues(new double[] {1}));
        clock.advance(Duration.ofMinutes(6));

        service.joinSettledDatapoints();

        assertEquals(5, store.keys().size());
    }

    @Test
    void datapointsFromBeforeAccountsAreNotCountedTwiceAfterARestart() {
        for (int second = 0; second < 3; second++) {
            put("Orders", "Count", clock.instant().getEpochSecond() + second, value(new Random(second)));
        }
        clock.advance(Duration.ofMinutes(6));
        service(new AccountAwareStorageBackend<>(store, null, "000000000000")).joinSettledDatapoints();
        assertEquals(1, store.keys().size());

        CloudWatchMetricsService restarted = service(new AccountAwareStorageBackend<>(store, null, "000000000000"));
        assertEquals(3, restarted.getMetricStatistics("Shop", "Orders", DIMENSIONS, clock.instant().minusSeconds(3_600),
                clock.instant(), 7_200, List.of("SampleCount"), null, REGION).getFirst().sampleCount());
    }

    private CloudWatchMetricsService service(StorageBackend<String, MetricDatum> metrics) {
        CloudWatchMetricsService made = new CloudWatchMetricsService(metrics, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"), null, clock);
        made.buildMetricKeyIndex();
        return made;
    }

    /** The statistics of {@code datum} as a datapoint of this metric, now for second 0. */
    private void put(String metric, String unit, long second, MetricDatum datum) {
        datum.setMetricName(metric);
        datum.setUnit(unit);
        datum.setTimestamp(second);
        datum.setDimensions(DIMENSIONS);
        service.putVendedMetricData(null, "Shop", List.of(datum), REGION, null);
    }

    // Whole numbers, whose sums do not depend on their order.
    private static MetricDatum value(Random random) {
        return MetricDatum.of("", "", random.nextInt(1_000), List.of(), 0);
    }

    private static MetricDatum batch(Random random) {
        List<Double> values = List.of((double) random.nextInt(1_000), (double) random.nextInt(1_000), 500.0);
        List<Double> counts = List.of(0.0, (double) random.nextInt(5), 2.0);
        return MetricValues.normalize(new MetricDatum(), "", values, counts, false).getFirst();
    }

    private static MetricDatum statisticSet(Random random) {
        MetricDatum datum = new MetricDatum();
        datum.setSampleCount(4);
        datum.setMinimum(random.nextInt(10));
        datum.setMaximum(100 + random.nextInt(10));
        datum.setSum(200 + random.nextInt(10));
        return datum;
    }
}
