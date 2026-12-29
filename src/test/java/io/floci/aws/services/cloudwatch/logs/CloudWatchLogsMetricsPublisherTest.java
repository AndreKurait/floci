package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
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

    private CloudWatchLogsMetricsPublisher publisher(boolean logs, boolean published, boolean metrics) {
        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().cloudwatchlogs().enabled()).thenReturn(logs);
        when(config.services().cloudwatchlogs().cloudwatchMetricsEnabled()).thenReturn(published);
        when(config.services().cloudwatchmetrics().enabled()).thenReturn(metrics);
        return new CloudWatchLogsMetricsPublisher(cloudWatch, resolver, config);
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
