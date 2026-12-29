package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.quarkus.runtime.StartupEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** IncomingLogEvents and IncomingBytes of AWS/Logs, by log group and for the account, as the user guide lists them. */
class CloudWatchLogsMetricsPublisherTest {

    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "111111111111";
    private static final String OTHER_ACCOUNT = "222222222222";
    private static final Instant TICK = Instant.now().truncatedTo(ChronoUnit.MINUTES).plusSeconds(1);

    private RegionResolver resolver;
    private CloudWatchMetricsService cloudWatch;
    private CloudWatchLogsMetricsPublisher publisher;

    @BeforeEach
    void setUp() {
        resolver = new RegionResolver(REGION, ACCOUNT);
        cloudWatch = new CloudWatchMetricsService(new InMemoryStorageFactory(ACCOUNT), resolver);
        publisher = publisher(true, true, true);
    }

    @Test
    void eachLogGroupAndTheAccountPublishWhatTheyTookIn() {
        ingest(ACCOUNT, REGION, "/shop/orders", "one", "gr\u00fcn");
        ingest(ACCOUNT, REGION, "/shop/orders", "three");
        ingest(ACCOUNT, REGION, "/shop/carts", "x");

        publisher.publish(TICK);

        assertTaken(group("/shop/orders"), TICK, 3, 3 + 5 + 5 + 3 * 26);
        assertTaken(group("/shop/carts"), TICK, 1, 1 + 26);
        assertTaken(List.of(), TICK, 4, 3 + 5 + 5 + 1 + 4 * 26);
    }

    @Test
    void aMinuteWithoutEventsHasNoDatapoint() {
        ingest(ACCOUNT, REGION, "/shop/orders", "one");
        publisher.publish(TICK);
        Instant next = TICK.plusSeconds(60);

        publisher.publish(next);

        assertTaken(group("/shop/orders"), TICK, 1, 29);
        assertNothing(group("/shop/orders"), next);
        assertNothing(List.of(), next);
    }

    @Test
    void anotherRegionKeepsItsOwnCount() {
        ingest(ACCOUNT, "us-east-1", "/shop/orders", "one");

        publisher.publish(TICK);

        assertNothing(group("/shop/orders"), TICK);
        assertNothing(List.of(), TICK);
    }

    @Test
    void nothingIsLostOrCountedTwiceWhenAMinuteEndsDuringThePuts() throws Exception {
        int writers = 4;
        int puts = 500;
        int ticks = 50;
        CountDownLatch started = new CountDownLatch(writers);
        try (ExecutorService pool = Executors.newFixedThreadPool(writers)) {
            List<Future<?>> running = new ArrayList<>();
            for (int writer = 0; writer < writers; writer++) {
                running.add(pool.submit(() -> {
                    started.countDown();
                    for (int put = 0; put < puts; put++) {
                        ingest(ACCOUNT, REGION, "/shop/orders", "one", "two");
                    }
                }));
            }
            assertTrue(started.await(10, TimeUnit.SECONDS));
            for (int tick = 0; tick < ticks; tick++) {
                publisher.publish(TICK.plusSeconds(60L * tick));
            }
            for (Future<?> each : running) {
                each.get(10, TimeUnit.SECONDS);
            }
        }
        publisher.publish(TICK.plusSeconds(60L * ticks));

        for (List<Dimension> dimensions : List.of(group("/shop/orders"), List.<Dimension>of())) {
            assertEquals(2 * writers * puts, sum("IncomingLogEvents", dimensions, ticks));
            assertEquals(2 * writers * puts * 29, sum("IncomingBytes", dimensions, ticks));
        }
    }

    @Test
    void aBatchWithoutAnAccountCountsForTheCaller() {
        ingest(null, REGION, "/shop/orders", "one");
        ingest("", REGION, "/shop/orders", "two");

        publisher.publish(TICK);

        assertTaken(group("/shop/orders"), TICK, 2, 58);
    }

    @Test
    void anotherAccountKeepsItsOwnCount() {
        ingest(OTHER_ACCOUNT, REGION, "/shop/orders", "one");

        publisher.publish(TICK);

        assertNothing(List.of(), TICK);
    }

    @Test
    void aMaskedEventCountsAsItWasSent() {
        LogEvent event = event("card ****");
        event.setUnmaskedMessage("card 4111111111111111");
        publisher.onLogEventsIngested(new LogEventsIngested(ACCOUNT, REGION, "/shop/orders", "s", List.of(event)));

        publisher.publish(TICK);

        assertTaken(group("/shop/orders"), TICK, 1, 21 + 26);
    }

    @Test
    void aResetDropsWhatWasNotPublishedYet() {
        ingest(ACCOUNT, REGION, "/shop/orders", "one");

        publisher.clear();
        publisher.publish(TICK);

        assertNothing(List.of(), TICK);
    }

    @Test
    void aClosedAccountTakesOnlyItsOwnCountsWithIt() {
        ingest(ACCOUNT, REGION, "/shop/orders", "one");

        publisher.purgeAccount(OTHER_ACCOUNT);
        publisher.publish(TICK);
        ingest(ACCOUNT, REGION, "/shop/orders", "two");
        publisher.purgeAccount(ACCOUNT);
        publisher.publish(TICK.plusSeconds(60));

        assertTaken(group("/shop/orders"), TICK, 1, 29);
        assertNothing(group("/shop/orders"), TICK.plusSeconds(60));
    }

    @Test
    void nothingIsCountedWhileTheSwitchOrOneOfTheTwoServicesIsOff() {
        for (CloudWatchLogsMetricsPublisher off : List.of(publisher(false, true, true), publisher(true, false, true),
                publisher(true, true, false))) {
            publisher = off;
            ingest(ACCOUNT, REGION, "/shop/orders", "one");

            publisher.publish(TICK);

            assertNothing(List.of(), TICK);
        }
    }

    /** The whole namespace is held to the 15 days, as that of every service that publishes its own metrics. */
    @Test
    void whatAClientPutIntoTheNamespaceGoesAfter15DaysOnlyWhileTheMetricsAreOn() {
        Instant put = TICK.truncatedTo(ChronoUnit.HOURS);
        for (boolean published : List.of(true, false)) {
            for (int days : List.of(15, 16)) {
                cloudWatch = new CloudWatchMetricsService(new InMemoryStorageFactory(ACCOUNT), resolver);
                for (String namespace : List.of("AWS/Logs", "Shop")) {
                    cloudWatch.putMetricData(namespace, List.of(MetricDatum.of("Mine", "None", 7, List.of(),
                            put.getEpochSecond())), REGION);
                }
                // Old datapoints go in the tick after the first minute of an hour.
                Clock clock = Clock.fixed(put.plus(days, ChronoUnit.DAYS).plusSeconds(61), ZoneOffset.UTC);
                ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);

                publisher(true, published, true, clock, scheduler).onStart(new StartupEvent());
                ArgumentCaptor<Runnable> tick = ArgumentCaptor.forClass(Runnable.class);
                verify(scheduler, times(published ? 1 : 0)).scheduleAtFixedRate(tick.capture(), anyLong(), anyLong(),
                        any());
                tick.getAllValues().forEach(Runnable::run);

                String name = "published " + published + ", " + days + " days";
                assertEquals(published && days > 15 ? 0 : 1, clientsDatapoints("AWS/Logs", put), name);
                assertEquals(1, clientsDatapoints("Shop", put), name);
            }
        }
    }

    private int clientsDatapoints(String namespace, Instant put) {
        return cloudWatch.getMetricStatistics(namespace, "Mine", List.of(), put, put.plusSeconds(60), 60,
                List.of("Sum"), null, REGION).size();
    }

    private CloudWatchLogsMetricsPublisher publisher(boolean logs, boolean published, boolean metrics) {
        return publisher(logs, published, metrics, Clock.systemUTC(), mock(ScheduledExecutorService.class));
    }

    private CloudWatchLogsMetricsPublisher publisher(boolean logs, boolean published, boolean metrics, Clock clock,
                                                     ScheduledExecutorService scheduler) {
        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().cloudwatchlogs().enabled()).thenReturn(logs);
        when(config.services().cloudwatchlogs().cloudwatchMetricsEnabled()).thenReturn(published);
        when(config.services().cloudwatchmetrics().enabled()).thenReturn(metrics);
        return new CloudWatchLogsMetricsPublisher(cloudWatch, resolver, config, clock, scheduler);
    }

    private void ingest(String account, String region, String logGroupName, String... messages) {
        List<LogEvent> events = Arrays.stream(messages).map(CloudWatchLogsMetricsPublisherTest::event).toList();
        publisher.onLogEventsIngested(new LogEventsIngested(account, region, logGroupName, "s", events));
    }

    private static LogEvent event(String message) {
        LogEvent event = new LogEvent();
        event.setMessage(message);
        return event;
    }

    private static List<Dimension> group(String logGroupName) {
        return List.of(new Dimension("LogGroupName", logGroupName));
    }

    private void assertTaken(List<Dimension> dimensions, Instant tick, double events, double bytes) {
        Datapoint eventCount = datapoint("IncomingLogEvents", dimensions, tick);
        Datapoint byteCount = datapoint("IncomingBytes", dimensions, tick);
        assertNotNull(eventCount);
        assertNotNull(byteCount);
        assertAll(
                () -> assertEquals(events, eventCount.sum(), "IncomingLogEvents"),
                () -> assertEquals("None", eventCount.unit(), "Unit of IncomingLogEvents"),
                () -> assertEquals(bytes, byteCount.sum(), "IncomingBytes"),
                () -> assertEquals("Bytes", byteCount.unit(), "Unit of IncomingBytes"));
    }

    /** What all ticks from {@link #TICK} to {@code minutes} minutes later published. */
    private double sum(String metricName, List<Dimension> dimensions, int minutes) {
        return cloudWatch.getMetricStatistics("AWS/Logs", metricName, dimensions, TICK.minusSeconds(120),
                        TICK.plusSeconds(60L * (minutes + 1)), 60, List.of("Sum"), null, REGION).stream()
                .mapToDouble(Datapoint::sum).sum();
    }

    private void assertNothing(List<Dimension> dimensions, Instant tick) {
        assertNull(datapoint("IncomingLogEvents", dimensions, tick));
        assertNull(datapoint("IncomingBytes", dimensions, tick));
    }

    /** The datapoint a tick at {@code tick} published, under the minute that had just ended. */
    private Datapoint datapoint(String metricName, List<Dimension> dimensions, Instant tick) {
        Instant minute = tick.minusSeconds(30).truncatedTo(ChronoUnit.MINUTES);
        List<Datapoint> points = cloudWatch.getMetricStatistics("AWS/Logs", metricName, dimensions, minute,
                minute.plusSeconds(60), 60, List.of("Sum"), null, REGION);
        assertTrue(points.size() <= 1, metricName + " has " + points.size() + " datapoints");
        return points.isEmpty() ? null : points.getFirst();
    }
}
