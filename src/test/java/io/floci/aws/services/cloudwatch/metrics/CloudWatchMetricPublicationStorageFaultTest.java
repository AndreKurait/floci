package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.testing.StorageTestBackends;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** Injects failures around real backend writes, not mock invocation counts. */
class CloudWatchMetricPublicationStorageFaultTest {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "eu-west-1";
    private static final TypeReference<Map<String, MetricDatum>> TYPE = new TypeReference<>() {};
    @TempDir Path directory;

    @ParameterizedTest
    @CsvSource({"memory,false", "memory,true", "persistent,false", "persistent,true",
            "hybrid,false", "hybrid,true", "wal,false", "wal,true"})
    void beforeAndAfterPartialCommitRemainSingleSamplesInEveryBackend(String mode, boolean after) {
        StorageBackend<String, MetricDatum> actual = backend(mode);
        AtomicBoolean armed = new AtomicBoolean(true);
        AccountAwareStorageBackend<MetricDatum> faulting = new AccountAwareStorageBackend<>(actual, null, ACCOUNT) {
            @Override
            public void putForAccount(String account, String key, MetricDatum value) {
                boolean fail = value.getValue() == 7 && armed.compareAndSet(true, false);
                if (fail && !after) { throw new IllegalStateException("before actual backend write"); }
                super.putForAccount(account, key, value);
                if (fail) { throw new IllegalStateException("after actual backend write"); }
            }
        };
        try {
            actual.load();
            CloudWatchMetricsService metrics = metrics(faulting);
            assertThrows(IllegalStateException.class, () -> batch(metrics));
            assertEquals(after ? 2 : 1, actual.keys().size(), "the fault surrounds the second actual write");
            batch(metrics);
            batch(metrics);
            statistics(metrics);
            assertEquals(3, actual.keys().size());
            actual.flush();
        } finally { StorageTestBackends.close(actual); }
        if (!mode.equals("memory")) {
            StorageBackend<String, MetricDatum> reloaded = backend(mode);
            try {
                reloaded.load();
                statistics(metrics(new AccountAwareStorageBackend<>(reloaded, null, ACCOUNT)));
                assertEquals(3, reloaded.keys().size());
            } finally { StorageTestBackends.close(reloaded); }
        }
    }

    @ParameterizedTest
    @CsvSource({"persistent", "hybrid", "wal"})
    void repeatedSamplesSurviveReloadWithoutChangingTheSnapshotFormat(String mode) {
        StorageBackend<String, MetricDatum> actual = backend(mode);
        List<CloudWatchMetricsService.Datapoint> expected;
        try {
            actual.load();
            CloudWatchMetricsService service = metrics(new AccountAwareStorageBackend<>(actual, null, ACCOUNT));
            MetricDatum datum = MetricDatum.of("Value", "Count", 7, List.of(), 120);
            service.publishRepeatedMetricForAccount(ACCOUNT, "App", datum, REGION, "repeated", 100);
            service.publishRepeatedMetricForAccount(ACCOUNT, "App", datum, REGION, "repeated", 101);
            expected = repeatedStatistics(service);
            assertEquals(707, expected.getFirst().sum());
            assertEquals(101, expected.getFirst().sampleCount());
            assertEquals(Map.of("p0", 7.0, "p100", 7.0), expected.getFirst().extendedStatistics());
            assertEquals(1, actual.keys().size());
            actual.flush();
        } finally { StorageTestBackends.close(actual); }
        StorageBackend<String, MetricDatum> reloaded = backend(mode);
        try {
            reloaded.load();
            assertEquals(expected, repeatedStatistics(metrics(new AccountAwareStorageBackend<>(reloaded, null, ACCOUNT))));
            assertEquals(1, reloaded.keys().size());
        } finally { StorageTestBackends.close(reloaded); }
    }

    @ParameterizedTest
    @CsvSource({"persistent", "hybrid", "wal"})
    void packedValuesAndLegacyScalarRetainStatisticsAfterReload(String mode) throws Exception {
        StorageBackend<String, MetricDatum> actual = backend(mode);
        List<CloudWatchMetricsService.Datapoint> before;
        try {
            actual.load();
            CloudWatchMetricsService service = new CloudWatchMetricsService(
                    new AccountAwareStorageBackend<>(actual, null, ACCOUNT), new InMemoryStorage<>(),
                    new RegionResolver(REGION, ACCOUNT), true);
            MetricDatum template = MetricDatum.of("Value", "Count", 0, List.of(), 120);
            service.putMetricData("App", MetricValues.fromJson(JacksonConfig.jsonMapper().readTree(
                    "{\"Values\":[3,7],\"Counts\":[2,1]}"), template), REGION);
            service.putMetricData("App", List.of(MetricDatum.of("Value", "Count", 11, List.of(), 120)), REGION);
            before = repeatedStatistics(service);
            assertEquals(2, actual.keys().size());
            assertEquals(24, before.getFirst().sum());
            assertEquals(4, before.getFirst().sampleCount());
            assertEquals(3, before.getFirst().minimum());
            assertEquals(11, before.getFirst().maximum());
            assertEquals(Map.of("p0", 3.0, "p100", 11.0), before.getFirst().extendedStatistics());
            actual.flush();
        } finally { StorageTestBackends.close(actual); }
        StorageBackend<String, MetricDatum> reloaded = backend(mode);
        try {
            reloaded.load();
            assertEquals(2, reloaded.keys().size());
            assertEquals(before, repeatedStatistics(metrics(new AccountAwareStorageBackend<>(reloaded, null, ACCOUNT))));
        } finally { StorageTestBackends.close(reloaded); }
    }

    private static List<CloudWatchMetricsService.Datapoint> repeatedStatistics(CloudWatchMetricsService service) {
        return service.getMetricStatistics("App", "Value", List.of(), Instant.ofEpochSecond(120),
                Instant.ofEpochSecond(179), 60, List.of("Sum", "SampleCount", "p0", "p100"), "Count", REGION);
    }

    private StorageBackend<String, MetricDatum> backend(String mode) {
        Path snapshot = directory.resolve(mode.equals("wal") ? "metrics-snapshot.json" : "metrics.json");
        return StorageTestBackends.create(mode, snapshot, directory.resolve("metrics.wal"), TYPE, 3_600_000);
    }

    private static CloudWatchMetricsService metrics(AccountAwareStorageBackend<MetricDatum> store) {
        return new CloudWatchMetricsService(store, new InMemoryStorage<>(), new RegionResolver(REGION, ACCOUNT));
    }

    private static void batch(CloudWatchMetricsService metrics) {
        double[] values = {3, 7, 3};
        for (int i = 0; i < values.length; i++) {
            MetricDatum datum = new MetricDatum();
            datum.setMetricName("Value"); datum.setValue(values[i]); datum.setTimestamp(120); datum.setUnit("Count");
            metrics.publishMetricForAccount(ACCOUNT, "App", datum, REGION, "stable-" + i);
        }
    }

    private static void statistics(CloudWatchMetricsService metrics) {
        List<CloudWatchMetricsService.Datapoint> points = metrics.getMetricStatistics("App", "Value", List.of(),
                Instant.ofEpochSecond(120), Instant.ofEpochSecond(179), 60, List.of("Sum", "SampleCount"), null, REGION);
        assertEquals(1, points.size());
        assertEquals(13, points.getFirst().sum());
        assertEquals(3, points.getFirst().sampleCount());
    }
}
