package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.testing.MutableClock;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Each datapoint goes once it is older than the retention, in every account and namespace, and none before. */
class CloudWatchMetricRetentionTest {

    private static final String REGION = "us-east-1";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final List<String> ACCOUNTS = List.of(DEFAULT_ACCOUNT, "111122223333");
    private static final List<String> NAMESPACES = List.of("Shop", "AWS/SQS");
    private static final List<Dimension> DIMENSIONS = List.of(new Dimension("Service", "orders"));

    // It starts at the full hour.
    private final MutableClock clock = new MutableClock();
    private final Instant start = clock.instant();
    private final InMemoryStorage<String, MetricDatum> store = new InMemoryStorage<>();

    /** The first write after the retention drops them. Each hour goes as a whole, when its last second is old enough. */
    @Test
    void datapointsOfEveryAccountAndNamespaceAreKeptForTheDaysThatAreSet() {
        CloudWatchMetricsService service = service(store, 3);
        for (String account : ACCOUNTS) {
            for (String namespace : NAMESPACES) {
                put(service, account, namespace, start);
                put(service, account, namespace, start.plusSeconds(3_599));
                put(service, account, namespace, start.plus(Duration.ofDays(1)));
            }
        }
        clock.advance(Duration.ofHours(3));
        service.tidy();
        assertEquals(8, store.keys().size());

        clock.advance(Duration.ofDays(3).minus(Duration.ofHours(2)).minusMinutes(1));
        service.tidy();
        assertEquals(8, store.keys().size());

        clock.advance(Duration.ofMinutes(1));
        put(service, DEFAULT_ACCOUNT, "Other", clock.instant());

        assertEquals(5, store.keys().size());
        for (String namespace : NAMESPACES) {
            assertEquals(List.of(start.plus(Duration.ofDays(1))), timestamps(service, namespace));
        }
    }

    @Test
    void withoutASettingTheyAreKeptForTheLongestThatCloudWatchKeepsThem() {
        CloudWatchMetricsService service = new CloudWatchMetricsService(store, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver(REGION, DEFAULT_ACCOUNT), null, clock);
        put(service, null, "Shop", start);

        clock.advance(Duration.ofDays(455));
        service.tidy();
        assertEquals(List.of(start), timestamps(service, "Shop"));

        clock.advance(Duration.ofHours(1));
        service.tidy();
        assertEquals(0, store.keys().size());
    }

    /** What a service publishes by itself goes after 15 days, and by the retention where that is less. */
    @Test
    void theRetentionHoldsBesideThatOfAServiceForItsOwnMetrics() {
        CloudWatchMetricsService service = service(store, 30);
        put(service, null, "AWS/SQS", start);
        put(service, null, "Shop", start);

        clock.advance(Duration.ofDays(15).plusHours(1));
        service.tidy();
        service.deleteMetricDataBefore("AWS/SQS", clock.instant().minus(Duration.ofDays(15)));

        assertEquals(List.of(), timestamps(service, "AWS/SQS"));
        assertEquals(List.of(start), timestamps(service, "Shop"));
    }

    /** AWS refuses a timestamp from more than two weeks before. Floci takes it, and the next round drops it. */
    @Test
    void aDatapointFromBeforeTheRetentionStaysUntilTheNextRound() {
        CloudWatchMetricsService service = service(store, 3);
        Instant longAgo = start.minus(Duration.ofDays(4));
        put(service, null, "Shop", longAgo);
        put(service, null, "Shop", start);
        assertEquals(List.of(longAgo, start), timestamps(service, "Shop"));

        service.tidy();

        assertEquals(List.of(start), timestamps(service, "Shop"));
    }

    @Test
    void whatStorageCannotDropIsStillReadAndGoesWithTheNextRound() {
        AtomicBoolean full = new AtomicBoolean();
        InMemoryStorage<String, MetricDatum> disk = new InMemoryStorage<>() {
            @Override
            public void delete(String key) {
                if (full.get()) {
                    throw new UncheckedIOException(new IOException("No space left on device"));
                }
                super.delete(key);
            }
        };
        CloudWatchMetricsService service = service(disk, 3);
        put(service, null, "Shop", start);
        clock.advance(Duration.ofDays(4));

        full.set(true);
        service.tidy();
        assertEquals(List.of(start), timestamps(service, "Shop"));

        full.set(false);
        service.tidy();
        assertEquals(0, disk.keys().size());
    }

    private CloudWatchMetricsService service(StorageBackend<String, MetricDatum> metrics, int retentionDays) {
        CloudWatchMetricsService service = new CloudWatchMetricsService(
                new AccountAwareStorageBackend<>(metrics, null, DEFAULT_ACCOUNT),
                new RegionResolver(REGION, DEFAULT_ACCOUNT), clock, retentionDays);
        service.joins = Runnable::run;
        return service;
    }

    private static void put(CloudWatchMetricsService service, String account, String namespace, Instant at) {
        service.putMetricDataForAccount(account, namespace,
                List.of(MetricDatum.of("Orders", "Count", 1, DIMENSIONS, at.getEpochSecond())), REGION);
    }

    /** The seconds of the default account's datapoints. */
    private List<Instant> timestamps(CloudWatchMetricsService service, String namespace) {
        return service.getMetricStatistics(namespace, "Orders", DIMENSIONS, start.minus(Duration.ofDays(10)),
                        clock.instant().plusSeconds(1), 1, List.of("Sum"), null, REGION).stream()
                .map(CloudWatchMetricsService.Datapoint::timestamp).toList();
    }
}
