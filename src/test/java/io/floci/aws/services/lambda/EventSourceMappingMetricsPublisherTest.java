package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.MetricsConfig;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.Answers;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * The AWS/Lambda event source mapping metrics as the Lambda developer guide lists them for a mapping with
 * {@code MetricsConfig.Metrics = EventCount}: one sample of each count per minute and mapping, zero when nothing
 * happened, under the dimension {@code EventSourceMappingUUID}.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EventSourceMappingMetricsPublisherTest {

    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "111111111111";
    private static final String QUEUE_ARN = "arn:aws:sqs:eu-west-1:111111111111:work";
    private static final String STREAM_ARN = "arn:aws:kinesis:eu-west-1:111111111111:stream/events";
    private static final String TOPIC_ARN = "arn:aws:kafka:eu-west-1:111111111111:cluster/c/1";

    private EsmStore store;
    private EventSourceMappingActivity activity;
    private CloudWatchMetricsService cloudWatch;
    private EventSourceMappingMetricsPublisher publisher;

    @BeforeEach
    void setUp() {
        RegionResolver resolver = new RegionResolver(REGION, ACCOUNT);
        store = new EsmStore(new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT));
        activity = new EventSourceMappingActivity();
        cloudWatch = new CloudWatchMetricsService(new InMemoryStorageFactory(ACCOUNT), resolver);
        publisher = new EventSourceMappingMetricsPublisher(store, activity, cloudWatch,
                mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS));
    }

    @Test
    void queueMappingReportsEachCountOfTheMinuteAndDeletedEventCount() {
        EventSourceMapping mapping = mapping("queue-esm", QUEUE_ARN, true, List.of("EventCount"));
        activity.polled("queue-esm", 10);
        activity.filteredOut("queue-esm", 2);
        activity.invoked("queue-esm", 8);
        activity.failedInvoke("queue-esm", 3);
        activity.deleted("queue-esm", 5);
        Instant tick = tick();

        publisher.publish(tick);

        assertSamples(datapoint(mapping, "PolledEventCount", tick), 1, 10, "Count");
        assertSamples(datapoint(mapping, "FilteredOutEventCount", tick), 1, 2, "Count");
        assertSamples(datapoint(mapping, "InvokedEventCount", tick), 1, 8, "Count");
        assertSamples(datapoint(mapping, "FailedInvokeEventCount", tick), 1, 3, "Count");
        assertSamples(datapoint(mapping, "DeletedEventCount", tick), 1, 5, "Count");
        assertNull(datapoint(mapping, "DroppedEventCount", tick));
        assertNull(datapoint(mapping, "OnFailureDestinationDeliveredEventCount", tick));
    }

    @Test
    void streamMappingReportsDroppedAndDeliveredEventCountsInsteadOfDeleted() {
        EventSourceMapping mapping = mapping("stream-esm", STREAM_ARN, true, List.of("EventCount"));
        activity.polled("stream-esm", 4);
        activity.dropped("stream-esm", 1);
        activity.onFailureDestinationDelivered("stream-esm", 2);
        Instant tick = tick();

        publisher.publish(tick);

        assertSamples(datapoint(mapping, "PolledEventCount", tick), 1, 4, "Count");
        assertSamples(datapoint(mapping, "DroppedEventCount", tick), 1, 1, "Count");
        assertSamples(datapoint(mapping, "OnFailureDestinationDeliveredEventCount", tick), 1, 2, "Count");
        assertNull(datapoint(mapping, "DeletedEventCount", tick));
    }

    @Test
    void aQuietMinuteGetsAZeroSampleOfEachCount() {
        EventSourceMapping mapping = mapping("quiet-esm", QUEUE_ARN, true, List.of("EventCount"));
        Instant tick = tick();

        publisher.publish(tick);

        for (String metric : List.of("PolledEventCount", "FilteredOutEventCount", "InvokedEventCount",
                "FailedInvokeEventCount", "DeletedEventCount")) {
            assertSamples(datapoint(mapping, metric, tick), 1, 0, "Count");
        }
    }

    @Test
    void countersStartOverAfterEachPublication() {
        EventSourceMapping mapping = mapping("drained-esm", QUEUE_ARN, true, List.of("EventCount"));
        activity.polled("drained-esm", 7);
        Instant first = tick();
        publisher.publish(first);
        Instant second = first.plusSeconds(60);

        publisher.publish(second);

        assertSamples(datapoint(mapping, "PolledEventCount", first), 1, 7, "Count");
        assertSamples(datapoint(mapping, "PolledEventCount", second), 1, 0, "Count");
    }

    @Test
    void aMappingWithoutTheSettingOrDisabledPublishesNothingAndKeepsNoActivity() {
        EventSourceMapping noSetting = mapping("plain-esm", QUEUE_ARN, true, null);
        EventSourceMapping off = mapping("off-esm", QUEUE_ARN, false, List.of("EventCount"));
        activity.polled("plain-esm", 3);
        activity.polled("off-esm", 3);
        Instant tick = tick();

        publisher.publish(tick);

        assertNull(datapoint(noSetting, "PolledEventCount", tick));
        assertNull(datapoint(off, "PolledEventCount", tick));
        assertEquals(0, activity.drain("plain-esm").polled());
        assertEquals(0, activity.drain("off-esm").polled());
    }

    @Test
    void aSourceFlociDoesNotPollPublishesNothing() {
        EventSourceMapping mapping = mapping("kafka-esm", TOPIC_ARN, true, List.of("EventCount"));
        Instant tick = tick();

        publisher.publish(tick);

        assertNull(datapoint(mapping, "PolledEventCount", tick));
    }

    @Test
    void aDeletedMappingLeavesNoActivityBehind() {
        mapping("gone-esm", QUEUE_ARN, true, List.of("EventCount"));
        activity.polled("gone-esm", 3);
        store.delete("gone-esm");

        publisher.publish(tick());

        assertEquals(0, activity.drain("gone-esm").polled());
    }

    private EventSourceMapping mapping(String uuid, String sourceArn, boolean enabled, List<String> metrics) {
        EventSourceMapping mapping = new EventSourceMapping();
        mapping.setUuid(uuid);
        mapping.setAccountId(ACCOUNT);
        mapping.setRegion(REGION);
        mapping.setEventSourceArn(sourceArn);
        mapping.setEnabled(enabled);
        if (metrics != null) {
            mapping.setMetricsConfig(new MetricsConfig(metrics));
        }
        store.saveForAccount(ACCOUNT, mapping);
        return mapping;
    }

    private static Instant tick() {
        return Instant.now().truncatedTo(ChronoUnit.MINUTES).plusSeconds(1);
    }

    /** The datapoint a tick at {@code tick} published, under the minute that had just ended. */
    private Datapoint datapoint(EventSourceMapping mapping, String metricName, Instant tick) {
        Instant minute = tick.minusSeconds(30).truncatedTo(ChronoUnit.MINUTES);
        List<Datapoint> points = cloudWatch.getMetricStatistics("AWS/Lambda", metricName,
                List.of(new Dimension("EventSourceMappingUUID", mapping.getUuid())), minute, minute.plusSeconds(60), 60,
                List.of("Sum"), null, REGION);
        assertTrue(points.size() <= 1, metricName + " has " + points.size() + " datapoints");
        return points.isEmpty() ? null : points.getFirst();
    }

    private static void assertSamples(Datapoint point, double sampleCount, double sum, String unit) {
        assertNotNull(point);
        assertAll(
                () -> assertEquals(sampleCount, point.sampleCount(), "SampleCount"),
                () -> assertEquals(sum, point.sum(), "Sum"),
                () -> assertEquals(unit, point.unit(), "Unit"));
    }
}
