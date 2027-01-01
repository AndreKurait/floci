package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricDataQuery;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricStat;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.testing.ManualClock;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The datapoints of a metric's day become one packed entry, and no answer changes by it. */
class CloudWatchPackedDaysTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final List<Dimension> DIMENSIONS = List.of(new Dimension("Service", "orders"));
    private static final List<String> STATISTICS =
            List.of("SampleCount", "Average", "Sum", "Minimum", "Maximum", "p0", "p50", "p99.5", "p100");
    private static final Instant START = Instant.parse("2026-12-01T00:00:00Z");
    private static final int HOUR = 3_600;
    private static final int DAY = 86_400;

    private final ManualClock clock = new ManualClock(START);
    private final InMemoryStorage<String, MetricDatum> store = new InMemoryStorage<>();
    private final CloudWatchMetricsService service = service(store);

    /**
     * Two and a half days of values, batches with counts and statistic sets that came in any order. Latency is of one
     * unit and has fractions, whose sums depend on their order, and several in a second. Size is of two units, and has
     * whole numbers and at most one in a second: of a request without a unit the first in a period names it.
     */
    @Test
    void everyPeriodStatisticPercentileAndFormulaStaysWhatItWas() {
        fill(service, new Random(20261201), 60 * HOUR);
        clock.advance(Duration.ofHours(60));
        Map<String, Object> before = answers(service);

        service.joinSettledDatapoints();
        assertEquals(before, answers(service));
        service.packSettledDays();

        assertEquals(Map.of("Latency Milliseconds", 3, "Size Bytes", 3, "Size None", 3), packedDays());
        assertTrue(store.keys().size() > 9, "The last three hours are not packed");
        assertEquals(before, answers(service));

        clock.advance(Duration.ofHours(2));
        service.tidy();
        assertTrue(store.keys().size() > 9, "What the day still has to add is less than three hours");
        clock.advance(Duration.ofDays(1));
        service.tidy();
        assertEquals(9, store.keys().size());
        assertEquals(before, answers(service));

        fillLatency(service, new Random(5), 60 * HOUR);
        Map<String, Object> withLateOnes = answers(service);
        assertNotEquals(before, withLateOnes);
        service.tidy();
        assertEquals(9, store.keys().size());
        assertEquals(withLateOnes, answers(service));
    }

    private static Map<String, Object> answers(CloudWatchMetricsService service) {
        Map<String, Object> answers = new LinkedHashMap<>();
        for (int[] part : new int[][] {
                {0, 60 * HOUR}, {DAY - 7, DAY + 9 * HOUR + 11}, {DAY - 1, DAY}, {DAY, DAY + 1}}) {
            for (int period : new int[] {1, 10, 60, 300, HOUR, DAY}) {
                for (String unit : new String[] {null, "Milliseconds", "Bytes"}) {
                    for (String metric : List.of("Latency", "Size")) {
                        answers.put(String.join(" ", metric, unit, period + "", part[0] + ""),
                                service.getMetricStatistics("Shop", metric, DIMENSIONS, START.plusSeconds(part[0]),
                                        START.plusSeconds(part[1]), period, STATISTICS, unit, REGION));
                    }
                }
                answers.put(period + " " + part[0], service.getMetricData(List.of(
                                query("latency", stat("Latency", period, "p90"), null),
                                query("size", stat("Size", period, "Average"), null),
                                query("formula", null, "latency * 3 / MAX(size) + SUM(latency)")),
                        START.plusSeconds(part[0]), START.plusSeconds(part[1]), "TimestampAscending", null, null,
                        REGION));
            }
        }
        answers.put("names", service.listMetrics("Shop", null, null, REGION).stream()
                .map(CloudWatchMetricsService::metricCursor).sorted().toList());
        assertFalse(((List<?>) answers.get("Latency Milliseconds 3600 0")).isEmpty());
        return answers;
    }

    private static MetricStat stat(String metric, int period, String statistic) {
        return new MetricStat("Shop", metric, DIMENSIONS, period, statistic, null);
    }

    private static MetricDataQuery query(String id, MetricStat stat, String expression) {
        return new MetricDataQuery(id, stat, expression, null, true);
    }

    private static void fill(CloudWatchMetricsService service, Random random, int seconds) {
        fillLatency(service, random, seconds);
        for (int second : random.ints(0, seconds).distinct().limit(4_000).toArray()) {
            put(service, "Size", random.nextBoolean() ? "Bytes" : "None", second, value(random.nextInt(1_000)));
        }
    }

    private static void fillLatency(CloudWatchMetricsService service, Random random, int seconds) {
        for (int second : random.ints(0, seconds).limit(4_000).toArray()) {
            MetricDatum latency = switch (random.nextInt(3)) {
                case 0 -> value(random.nextGaussian());
                case 1 -> MetricValues.normalize(new MetricDatum(), "", List.of(random.nextDouble(), 1.1),
                        List.of(random.nextDouble(), 3.0), false).getFirst();
                default -> statisticSet(random);
            };
            put(service, "Latency", "Milliseconds", second, latency);
        }
    }

    /** The alarm of each service has one datapoint for each hour of the day before, and the same reason. */
    @Test
    void anAlarmOverTheDayBeforeDecidesTheSame() {
        CloudWatchMetricsService packed = service;
        CloudWatchMetricsService unpacked = service(new InMemoryStorage<>());
        List<MetricAlarm> decided = new ArrayList<>();
        for (CloudWatchMetricsService metrics : List.of(packed, unpacked)) {
            fill(metrics, new Random(1), DAY);
            metrics.putMetricAlarm(alarm(), REGION);
        }
        clock.advance(Duration.ofSeconds(DAY + 3 * HOUR));
        packed.tidy();
        assertEquals(1, packedDays().get("Latency Milliseconds"));

        for (CloudWatchMetricsService metrics : List.of(packed, unpacked)) {
            new AlarmEvaluator(metrics, noActions(), clock, mock(ScheduledExecutorService.class)).evaluateAll();
            decided.add(metrics.describeAlarms(List.of("slow"), null, REGION).getFirst());
        }

        assertEquals("ALARM", decided.getFirst().getStateValue());
        assertEquals(decided.getLast().getStateReason(), decided.getFirst().getStateReason());
        assertEquals(decided.getLast().getStateReasonData(), decided.getFirst().getStateReasonData());
    }

    private static MetricAlarm alarm() {
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("slow");
        alarm.setNamespace("Shop");
        alarm.setMetricName("Latency");
        alarm.setDimensions(DIMENSIONS);
        alarm.setStatistic("Sum");
        alarm.setPeriod(HOUR);
        alarm.setEvaluationPeriods(24);
        alarm.setDatapointsToAlarm(20);
        alarm.setThreshold(5);
        alarm.setComparisonOperator("GreaterThanThreshold");
        return alarm;
    }

    @SuppressWarnings("unchecked")
    private static Instance<AlarmActionHandler> noActions() {
        Instance<AlarmActionHandler> handlers = mock(Instance.class);
        when(handlers.iterator()).thenAnswer(ignored -> Collections.emptyIterator());
        return handlers;
    }

    /** What comes late waits in an entry of its own for the next round, and the metric and unit keep one packed day. */
    @Test
    void lateDatapointsAreReadAtOnceAndJoinTheirDay() {
        everyMinute(DAY);
        clock.advance(Duration.ofSeconds(DAY + 3 * HOUR));
        service.tidy();
        String day = theOnlyKey();

        for (int late = 1; late <= 5; late++) {
            put(service, "Orders", "Count", late * 5_000, value(100));
            assertEquals(2, store.keys().size());
            assertEquals(1_439 * 720 + late * 100, sum());

            service.tidy();

            assertEquals(day, theOnlyKey());
            assertEquals(1_439 * 720 + late * 100, sum());
            clock.advance(Duration.ofHours(7));
        }
    }

    /** With each round a day would be opened and written again for every few datapoints. */
    @Test
    void aDayUnderWayTakesSeveralHoursAtOnce() {
        List<MetricDatum> forms = new ArrayList<>();
        for (int hour = 0; hour < 27; hour++) {
            for (int minute = 0; minute < 60; minute++) {
                put(service, "Orders", "Count", hour * HOUR + minute * 60, value(1));
            }
            clock.advance(Duration.ofHours(1));
            service.tidy();
            store.scan(key -> key.startsWith(MetricKeyIndex.DAYS)).stream()
                    .filter(form -> forms.isEmpty() || forms.getLast() != form).forEach(forms::add);
        }

        assertEquals(8, forms.size());
        assertEquals((1 << 24) - 1, MetricDay.hours(forms.getLast()));
        assertEquals(27 * 60, sum());
    }

    /** A day is opened as a whole, so one with very many values would fill the memory. Hours go in whole, in order. */
    @Test
    void theHoursThatADayHasNoRoomForStayAsTheyAre() {
        for (int hour = 0; hour < 5; hour++) {
            fillHour(service, hour, hour == 4 ? 5_000 : 100_000);
        }
        clock.advance(Duration.ofDays(2));
        List<Datapoint> before = minutes(service);

        service.tidy();

        // The last hour would have room, but no hour goes in before one that is earlier.
        assertEquals(4, store.keys().size());
        assertEquals(0b11, MetricDay.hours(theOnlyDay()));
        assertEquals(200_000, MetricDay.samples(theOnlyDay()));
        assertEquals(before, minutes(service));

        put(service, "Orders", "Count", 60, value(7));
        put(service, "Orders", "Count", 2 * HOUR + 60, value(7));
        List<Datapoint> withLateOnes = minutes(service);
        for (int round = 0; round < 2; round++) {
            service.tidy();
            assertEquals(4, store.keys().size());
            assertEquals(200_001, MetricDay.samples(theOnlyDay()));
            assertEquals(withLateOnes, minutes(service));
        }
    }

    /** What comes late stays beside the day, and no round opens it: it is damaged here, and nothing notes that. */
    @Test
    void aFullDayTakesNothingAndIsNotOpenedForIt() {
        CloudWatchMetricsService unpacked = service(new InMemoryStorage<>());
        for (CloudWatchMetricsService metrics : List.of(service, unpacked)) {
            fillHour(metrics, 0, MetricDay.MAX_SAMPLES / 2);
            fillHour(metrics, 1, MetricDay.MAX_SAMPLES / 2);
        }
        clock.advance(Duration.ofDays(2));
        service.tidy();
        unpacked.joinSettledDatapoints();
        MetricDatum full = theOnlyDay();
        assertEquals(MetricDay.MAX_SAMPLES, MetricDay.samples(full));
        assertEquals(1, store.keys().size());
        put(service, "Orders", "Count", 10, value(0.1));
        put(unpacked, "Orders", "Count", 10, value(0.1));
        List<Datapoint> withLateOne = minutes(unpacked);
        assertEquals(withLateOne, minutes(service));
        int[] ints = full.getSampleOffsets();
        int[] damaged = ints.clone();
        damaged[damaged.length / 2] ^= 1 << 13;

        full.setSampleOffsets(damaged);
        assertEquals(List.of(), warnings(() -> {
            for (int round = 0; round < 3; round++) {
                service.tidy();
            }
        }));
        full.setSampleOffsets(ints);

        assertSame(full, theOnlyDay());
        assertEquals(2, store.keys().size());
        assertEquals(withLateOne, minutes(service));
        // Its two hours, and the entry beside it, which counts for itself and is younger than the hour that it is of.
        service.deleteOldestMetricData("Shop", 3);
        assertEquals(withLateOne, minutes(service));
        service.deleteOldestMetricData("Shop", 2);
        assertEquals(0b10, MetricDay.hours(theOnlyDay()));
        assertEquals(MetricDay.MAX_SAMPLES / 2, MetricDay.samples(theOnlyDay()));
        assertEquals(2, store.keys().size());
    }

    /** That many values in the first half minute of an hour, the first two hundred of each second with fractions. */
    private static void fillHour(CloudWatchMetricsService service, int hour, int samples) {
        Random random = new Random(hour);
        for (int second = 0; second < samples / 5_000; second++) {
            List<Double> values = new ArrayList<>(Collections.nCopies(4_800, 1.0 + hour));
            random.doubles(200).forEach(values::add);
            put(service, "Orders", "Count", hour * HOUR + second,
                    MetricValues.normalize(new MetricDatum(), "", values, null, false).getFirst());
        }
    }

    private List<Datapoint> minutes(CloudWatchMetricsService service) {
        return service.getMetricStatistics("Shop", "Orders", DIMENSIONS, START, clock.instant(), 60, STATISTICS, null,
                REGION);
    }

    private MetricDatum theOnlyDay() {
        List<MetricDatum> days = store.scan(key -> key.startsWith(MetricKeyIndex.DAYS));
        assertEquals(1, days.size());
        return days.getFirst();
    }

    @Test
    void aMetricWithOneEntryInADayKeepsIt() {
        put(service, "Orders", "Count", 5, value(1));
        clock.advance(Duration.ofDays(3));

        service.tidy();

        assertEquals(Map.of(), packedDays());
        assertEquals(1, sum());
    }

    /** In memory an exchange changes entry by entry. What stops it, such as a full heap, leaves the former entries. */
    @Test
    void inMemoryARoundThatIsBrokenOffLeavesWhatWasThere() {
        for (boolean packedBefore : new boolean[] {false, true}) {
            int changes = packedBefore ? 1 + 3 : 1 + 6;
            for (int done = 0; done < changes; done++) {
                BreakingMemory memory = new BreakingMemory();
                CloudWatchMetricsService broken = service(new AccountAwareStorageBackend<>(memory, null, ACCOUNT));
                hours(broken, 0, packedBefore ? 3 : 6);
                if (packedBefore) {
                    broken.packSettledDays();
                    hours(broken, 3, 6);
                }
                Map<String, MetricDatum> before = memory.entries();
                assertEquals(changes - (packedBefore ? 0 : 1), before.size());

                memory.untilFailure = done;
                assertThrows(OutOfMemoryError.class, broken::packSettledDays);

                assertEquals(before, memory.entries());
                assertEquals(6, sum(broken));
                broken.packSettledDays();
                assertEquals(1, memory.entries().size());
                assertEquals(6, sum(broken));
            }
        }
    }

    /** A store that throws once, when it has made as many changes as it is told. */
    private static final class BreakingMemory extends InMemoryStorage<String, MetricDatum> {
        private int untilFailure = -1;

        @Override
        public void put(String key, MetricDatum value) {
            change();
            super.put(key, value);
        }

        @Override
        public void delete(String key) {
            change();
            super.delete(key);
        }

        private void change() {
            if (untilFailure-- == 0) {
                throw new OutOfMemoryError("Java heap space");
            }
        }

        private Map<String, MetricDatum> entries() {
            Map<String, MetricDatum> entries = new HashMap<>();
            keys().forEach(key -> entries.put(key, get(key).orElseThrow()));
            return entries;
        }
    }

    /** On a disk an exchange is one commit, and one that fails changes nothing. */
    @Test
    @SuppressWarnings("unchecked")
    void onADiskARoundThatIsBrokenOffLeavesWhatWasThere() {
        StorageBackend<String, MetricDatum> disk = mock(StorageBackend.class, delegatesTo(store));
        CloudWatchMetricsService onDisk = service(new AccountAwareStorageBackend<>(disk, null, ACCOUNT));
        hours(onDisk, 0, 6);
        doThrow(new UncheckedIOException(new IOException("No space left on device"))).doAnswer(call -> {
            store.apply(call.<StorageBatch<String, MetricDatum>>getArgument(0));
            return null;
        }).when(disk).apply(any());

        onDisk.packSettledDays();
        assertEquals(6, store.keys().size());
        assertEquals(6, sum(onDisk));

        onDisk.packSettledDays();
        assertEquals(1, store.keys().size());
        assertEquals(6, sum(onDisk));
    }

    /** One entry for each of these hours, and the clock three hours after the last. */
    private void hours(CloudWatchMetricsService metrics, int from, int to) {
        for (int hour = from; hour < to; hour++) {
            put(metrics, "Orders", "Count", hour * HOUR, value(1));
        }
        clock.advance(Duration.between(clock.instant(), START.plusSeconds((to + 3) * HOUR)));
    }

    /** What is read to be packed can go or change before it is exchanged. */
    @Test
    void whatIsDroppedOrChangedMeanwhileDoesNotComeBack() {
        AtomicReference<Runnable> meanwhile = new AtomicReference<>(() -> { });
        InMemoryStorage<String, MetricDatum> memory = new InMemoryStorage<>() {
            @Override
            public Optional<MetricDatum> get(String key) {
                Optional<MetricDatum> read = super.get(key);
                if (key.contains(MetricKeyIndex.timestampSegment(START.getEpochSecond() + 5 * HOUR))) {
                    meanwhile.getAndSet(() -> { }).run();
                }
                return read;
            }
        };
        CloudWatchMetricsService busy = service(new AccountAwareStorageBackend<>(memory, null, ACCOUNT));
        MetricDatum published = MetricDatum.of("Orders", "Count", 1, DIMENSIONS, START.getEpochSecond() + 2 * HOUR);
        busy.publishMetricForAccount(ACCOUNT, "Shop", published, REGION, "first");
        hours(busy, 3, 6);

        published.setValue(10);
        meanwhile.set(() -> busy.publishMetricForAccount(ACCOUNT, "Shop", published, REGION, "first"));
        busy.packSettledDays();
        assertEquals(4, memory.keys().size());
        assertEquals(13, sum(busy));

        meanwhile.set(() -> busy.deleteMetricDataBefore("Shop", START.plusSeconds(3 * HOUR)));
        busy.packSettledDays();
        assertEquals(3, memory.keys().size());
        assertEquals(3, sum(busy));

        meanwhile.set(busy::beforeReset);
        busy.packSettledDays();
        assertEquals(3, memory.keys().size());
        busy.afterReset();

        busy.packSettledDays();
        assertEquals(1, memory.keys().size());
        assertEquals(3, sum(busy));
    }

    /** Such as one that a later version wrote. It goes with its age, as the others do. */
    @Test
    void aDayThatCannotBeOpenedStaysAndIsLeftOutOfAnswers() {
        everyMinute(2 * DAY);
        clock.advance(Duration.ofSeconds(2 * DAY + 3 * HOUR));
        service.tidy();
        double all = sum();
        String key = store.keys().stream().min(String::compareTo).orElseThrow();
        MetricDatum later = store.get(key).orElseThrow();
        int[] ints = later.getSampleOffsets();
        ints[0]++;
        later.setSampleOffsets(ints);
        put(service, "Orders", "Count", 600, value(5));
        put(service, "Orders", "Count", DAY + 600, value(7));
        // The minutes of the second day, and what has come since.
        double left = all - 1_439 * 720 + 5 + 7;

        List<String> warnings = warnings(() -> {
            assertEquals(left, sum());
            for (int round = 0; round < 3; round++) {
                service.tidy();
                assertEquals(left, sum());
            }
        });

        assertEquals(1, warnings.size());
        assertTrue(warnings.getFirst().contains(key), warnings.getFirst());
        assertSame(later, store.get(key).orElseThrow());
        assertEquals(3, store.keys().size());
        assertEquals(1, service.listMetrics("Shop", "Orders", null, REGION).size());
        service.deleteOldestMetricData("Shop", 5);
        assertSame(later, store.get(key).orElseThrow());

        service.deleteMetricDataBefore("Shop", START.plusSeconds(DAY));
        assertFalse(store.keys().contains(key));
    }

    /** What the service's log warns of while {@code action} runs. */
    private static List<String> warnings(Runnable action) {
        List<String> warnings = new CopyOnWriteArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    warnings.add(record.getMessage() + " " + Arrays.toString(record.getParameters()));
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger logger = Logger.getLogger(CloudWatchMetricsService.class.getName());
        logger.addHandler(handler);
        try {
            action.run();
        } finally {
            logger.removeHandler(handler);
        }
        return warnings;
    }

    /** A day has as many entries as it has hours with datapoints, and its oldest hours go first. */
    @Test
    void theCeilingOfANamespaceCountsTheHoursOfADay() {
        everyMinute(2 * DAY);
        clock.advance(Duration.ofSeconds(2 * DAY + 3 * HOUR));
        service.tidy();
        assertEquals(2, store.keys().size());

        service.deleteOldestMetricData("Shop", 48);
        assertEquals(List.of(0, 47), hoursLeft());
        service.deleteOldestMetricData("Shop", 40);
        assertEquals(List.of(12, 47), hoursLeft());
        assertEquals(2, store.keys().size());
        service.deleteOldestMetricData("Shop", 20);
        assertEquals(List.of(30, 47), hoursLeft());
        assertEquals(1, store.keys().size());
        assertEquals(18 * 60, service.getMetricStatistics("Shop", "Orders", DIMENSIONS, START, clock.instant(),
                30 * DAY, List.of("SampleCount"), null, REGION).getFirst().sampleCount());
    }

    private List<Integer> hoursLeft() {
        List<Integer> hours = service.getMetricStatistics("Shop", "Orders", DIMENSIONS, START, clock.instant(), HOUR,
                        List.of("Sum"), null, REGION).stream()
                .map(hour -> (int) Duration.between(START, hour.timestamp()).toHours()).toList();
        assertEquals(hours.getLast() - hours.getFirst() + 1, hours.size());
        return List.of(hours.getFirst(), hours.getLast());
    }

    /** By the last of its datapoints, whether the retention or a service with its own drops them. */
    @Test
    void aPackedDayIsKeptUntilItsLastDatapointIsOldEnough() {
        for (boolean byRetention : new boolean[] {true, false}) {
            ManualClock own = new ManualClock(START.plusSeconds(DAY + 3 * HOUR));
            InMemoryStorage<String, MetricDatum> memory = new InMemoryStorage<>();
            CloudWatchMetricsService metrics = new CloudWatchMetricsService(memory,
                    new RegionResolver(REGION, ACCOUNT), own, byRetention ? 5 : 455);
            metrics.joins = round -> { };
            put(metrics, "Orders", "Count", 0, value(1));
            put(metrics, "Orders", "Count", DAY - 1, value(1));
            metrics.tidy();
            assertEquals(1, memory.keys().size());

            own.advance(Duration.ofDays(5).minusHours(3).minusSeconds(1));
            dropOlderThanFiveDays(metrics, own, byRetention);
            assertEquals(2, sum(metrics));

            own.advance(Duration.ofSeconds(1));
            dropOlderThanFiveDays(metrics, own, byRetention);
            assertEquals(0, memory.keys().size());
        }
    }

    private static void dropOlderThanFiveDays(CloudWatchMetricsService metrics, ManualClock own, boolean byRetention) {
        if (byRetention) {
            metrics.tidy();
        } else {
            metrics.deleteMetricDataBefore("Shop", own.instant().minus(Duration.ofDays(5)));
        }
    }

    /** In memory from the files of another run, which are only read there. */
    @ParameterizedTest
    @CsvSource({"persistent,persistent", "hybrid,hybrid", "wal,wal", "persistent,memory", "hybrid,memory"})
    void packedDaysAreReadAfterARestart(String mode, String next, @TempDir Path directory) {
        clock.advance(Duration.ofHours(60));
        Map<String, Object> before;
        StorageFactory first = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            CloudWatchMetricsService written = service(metricStore(first));
            fill(written, new Random(3), 60 * HOUR);
            before = answers(written);
            written.tidy();
            assertEquals(before, answers(written));
        } finally {
            first.shutdownAll();
        }

        EmulatorConfig config = StorageFactories.config(directory, ACCOUNT);
        when(config.storage().memory().loadOnStart()).thenReturn(true);
        StorageFactory second = StorageFactories.open(config, next);
        try {
            StorageBackend<String, MetricDatum> read = metricStore(second);
            assertEquals(9, read.keys().stream().filter(key -> key.startsWith(MetricKeyIndex.DAYS)).count());
            assertTrue(read.keys().size() > 9);
            CloudWatchMetricsService restarted = service(read);
            assertEquals(before, answers(restarted));

            clock.advance(Duration.ofDays(1));
            restarted.tidy();

            assertEquals(9, read.keys().size());
            assertEquals(before, answers(restarted));
        } finally {
            second.shutdownAll();
        }
    }

    private static StorageBackend<String, MetricDatum> metricStore(StorageFactory factory) {
        return factory.create("cloudwatchmetrics", "cwmetrics.json", new TypeReference<Map<String, MetricDatum>>() { },
                WriteProfile.APPEND_HEAVY);
    }

    /** Until storage has loaded there is no key index, and a read looks at every key. */
    @Test
    void packedDaysAreReadBeforeTheKeyIndexIsBuilt() {
        fill(service, new Random(4), 60 * HOUR);
        clock.advance(Duration.ofHours(60));
        service.tidy();
        Map<String, Object> indexed = answers(service);

        service.beforeReset();

        assertEquals(indexed, answers(service));
    }

    /** Two accounts and two metrics whose names have the separator of a key keep days of their own. */
    @Test
    void eachMetricAndAccountHasItsOwnDays() {
        AccountAwareStorageBackend<MetricDatum> accounts = AccountAwareStorageBackend.inMemory(ACCOUNT);
        CloudWatchMetricsService shared = service(accounts);
        List<String> names = List.of("Orders", "Orders::0000000000001", "packed:days::Orders");
        for (String account : List.of(ACCOUNT, "111122223333")) {
            for (String name : names) {
                for (int hour = 0; hour < 4; hour++) {
                    shared.putMetricDataForAccount(account, "Shop", List.of(MetricDatum.of(name, "Count/Second", 1,
                            DIMENSIONS, START.getEpochSecond() + hour * HOUR)), REGION);
                }
            }
        }
        clock.advance(Duration.ofHours(7));

        shared.packSettledDays();

        for (String account : List.of(ACCOUNT, "111122223333")) {
            assertEquals(3, accounts.keysForAccount(account).size());
        }
        assertEquals(names.stream().sorted().toList(), shared.listMetrics("Shop", null, null, REGION).stream()
                .map(CloudWatchMetricsService.MetricIdentity::metricName).sorted().toList());
        for (String name : names) {
            assertEquals(4, shared.getMetricStatistics("Shop", name, DIMENSIONS, START, clock.instant(), DAY,
                    List.of("Sum"), "Count/Second", REGION).getFirst().sum());
        }
    }

    private void everyMinute(int seconds) {
        for (int second = 0; second < seconds; second += 60) {
            put(service, "Orders", "Count", second, value(second / 60));
        }
    }

    private double sum() {
        return sum(service);
    }

    private static double sum(CloudWatchMetricsService service) {
        return service.getMetricStatistics("Shop", "Orders", DIMENSIONS, START, START.plusSeconds(30 * DAY), 30 * DAY,
                List.of("Sum"), null, REGION).stream().mapToDouble(Datapoint::sum).sum();
    }

    private String theOnlyKey() {
        assertEquals(1, store.keys().size());
        return store.keys().iterator().next();
    }

    /** How many packed days each metric has, by name and unit. */
    private Map<String, Integer> packedDays() {
        Map<String, Integer> days = new TreeMap<>();
        store.scan(key -> key.startsWith(MetricKeyIndex.DAYS)).stream().filter(MetricDay::isPacked)
                .forEach(day -> days.merge(day.getMetricName() + " " + day.getUnit(), 1, Integer::sum));
        return days;
    }

    /** Its rounds run only when a test calls for one. */
    private CloudWatchMetricsService service(StorageBackend<String, MetricDatum> metrics) {
        CloudWatchMetricsService made =
                new CloudWatchMetricsService(metrics, new RegionResolver(REGION, ACCOUNT), clock, 455);
        made.joins = round -> { };
        return made;
    }

    private static MetricDatum value(double value) {
        return MetricDatum.of("", "", value, List.of(), 0);
    }

    private static MetricDatum statisticSet(Random random) {
        MetricDatum datum = new MetricDatum();
        datum.setSampleCount(1 + random.nextInt(9));
        datum.setMinimum(random.nextDouble());
        datum.setMaximum(1 + random.nextDouble());
        datum.setSum(random.nextGaussian() * 9);
        return datum;
    }

    /** The statistics of {@code datum} as a datapoint of this metric, {@code second} seconds from the start. */
    private static void put(CloudWatchMetricsService service, String metric, String unit, int second,
                            MetricDatum datum) {
        datum.setMetricName(metric);
        datum.setUnit(unit);
        datum.setTimestamp(START.getEpochSecond() + second);
        datum.setDimensions(DIMENSIONS);
        service.putVendedMetricData(null, "Shop", List.of(datum), REGION, null);
    }
}
