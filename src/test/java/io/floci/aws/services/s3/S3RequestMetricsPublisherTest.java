package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.s3.S3RequestMetricsActivity.Request;
import io.floci.aws.services.s3.S3RequestMetricsActivity.Target;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.Answers;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * The AWS/S3 request metrics as S3 sends them for a bucket that has a metrics configuration: per filter and minute
 * one sample of each request metric for each request the filter selected, under the BucketName and FilterId
 * dimensions, and nothing for a metric no request had.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class S3RequestMetricsPublisherTest {

    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "111111111111";

    private S3RequestMetricsActivity activity;
    private CloudWatchMetricsService cloudWatch;
    private S3RequestMetricsPublisher publisher;

    @BeforeEach
    void setUp() {
        activity = new S3RequestMetricsActivity();
        cloudWatch = new CloudWatchMetricsService(new InMemoryStorageFactory(ACCOUNT),
                new RegionResolver(REGION, ACCOUNT));
        publisher = new S3RequestMetricsPublisher(activity, cloudWatch,
                mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS));
    }

    @Test
    void aFilterPublishesOneSamplePerRequestItSelectedForEachMetricTheRequestHas() {
        Target target = target("photos", "images");
        activity.record(target, new Request(S3RequestMetricsActivity.GET_REQUESTS, 500, 0, 200, 4, 10));
        activity.record(target, new Request(S3RequestMetricsActivity.PUT_REQUESTS, 0, 300, 200, 2, 6));
        activity.record(target, new Request(S3RequestMetricsActivity.GET_REQUESTS, 0, 0, 404, 1, 1));
        Instant tick = tick();

        publisher.publish(tick);

        assertSamples(datapoint("photos", "images", "AllRequests", tick), 3, 3, 1, 1, "Count");
        assertSamples(datapoint("photos", "images", "GetRequests", tick), 2, 2, 1, 1, "Count");
        assertSamples(datapoint("photos", "images", "PutRequests", tick), 1, 1, 1, 1, "Count");
        assertSamples(datapoint("photos", "images", "BytesDownloaded", tick), 1, 500, 500, 500, "Bytes");
        assertSamples(datapoint("photos", "images", "BytesUploaded", tick), 1, 300, 300, 300, "Bytes");
        assertSamples(datapoint("photos", "images", "4xxErrors", tick), 3, 1, 0, 1, "Count");
        assertSamples(datapoint("photos", "images", "5xxErrors", tick), 3, 0, 0, 0, "Count");
        assertSamples(datapoint("photos", "images", "FirstByteLatency", tick), 3, 7, 1, 4, "Milliseconds");
        assertSamples(datapoint("photos", "images", "TotalRequestLatency", tick), 3, 17, 1, 10, "Milliseconds");
        assertEquals(Map.of("p50", 6.0),
                datapoint("photos", "images", "TotalRequestLatency", tick).extendedStatistics());
        assertNull(datapoint("photos", "images", "DeleteRequests", tick));
        assertNull(datapoint("photos", "images", "ListRequests", tick));
    }

    @Test
    void serverErrorsAreCountedAsFiveXxErrors() {
        Target target = target("photos", "all");
        activity.record(target, new Request(S3RequestMetricsActivity.GET_REQUESTS, 0, 0, 503, 1, 1));
        activity.record(target, new Request(S3RequestMetricsActivity.GET_REQUESTS, 0, 0, 200, 1, 1));
        Instant tick = tick();

        publisher.publish(tick);

        assertSamples(datapoint("photos", "all", "5xxErrors", tick), 2, 1, 0, 1, "Count");
        assertSamples(datapoint("photos", "all", "4xxErrors", tick), 2, 0, 0, 0, "Count");
    }

    @Test
    void eachFilterOfABucketPublishesUnderItsOwnFilterId() {
        Target images = target("photos", "images");
        activity.record(images, new Request(S3RequestMetricsActivity.GET_REQUESTS, 10, 0, 200, 1, 1));
        activity.record(images, new Request(S3RequestMetricsActivity.GET_REQUESTS, 10, 0, 200, 1, 1));
        activity.record(target("photos", "EntireBucket"),
                new Request(S3RequestMetricsActivity.LIST_REQUESTS, 40, 0, 200, 1, 1));
        Instant tick = tick();

        publisher.publish(tick);

        assertSamples(datapoint("photos", "images", "AllRequests", tick), 2, 2, 1, 1, "Count");
        assertSamples(datapoint("photos", "EntireBucket", "AllRequests", tick), 1, 1, 1, 1, "Count");
        assertSamples(datapoint("photos", "EntireBucket", "ListRequests", tick), 1, 1, 1, 1, "Count");
        assertNull(datapoint("photos", "images", "ListRequests", tick));
    }

    @Test
    void aMinuteWithoutRequestsPublishesNothingAndDoesNotRepeatTheLastMinute() {
        Target images = target("photos", "images");
        activity.record(images, new Request(S3RequestMetricsActivity.GET_REQUESTS, 10, 0, 200, 1, 1));
        Instant tick = tick();
        publisher.publish(tick);

        publisher.publish(tick.plusSeconds(60));

        assertNotNull(datapoint("photos", "images", "AllRequests", tick));
        assertNull(datapoint("photos", "images", "AllRequests", tick.plusSeconds(60)));
    }

    @Test
    void anOverdueTickDoesNotPublishTheSamplesOfTheNextMinute() {
        Target target = target("photos", "images");
        activity.record(target, new Request(S3RequestMetricsActivity.GET_REQUESTS, 10, 0, 200, 1, 1));
        Instant tick = tick();
        publisher.publish(tick);
        activity.record(target, new Request(S3RequestMetricsActivity.GET_REQUESTS, 10, 0, 200, 1, 1));

        publisher.publish(tick.plusSeconds(1));
        publisher.publish(tick.plusSeconds(60));

        assertSamples(datapoint("photos", "images", "AllRequests", tick), 1, 1, 1, 1, "Count");
        assertSamples(datapoint("photos", "images", "AllRequests", tick.plusSeconds(60)), 1, 1, 1, 1, "Count");
    }

    private static Target target(String bucket, String filterId) {
        return new Target(ACCOUNT, REGION, bucket, filterId, "arn:aws:s3:::" + bucket, Map.of());
    }

    private static Instant tick() {
        return Instant.now().truncatedTo(ChronoUnit.MINUTES).plusSeconds(1);
    }

    /** The datapoint a tick at {@code tick} published, under the minute that had just ended. */
    private Datapoint datapoint(String bucket, String filterId, String metricName, Instant tick) {
        Instant minute = tick.minusSeconds(30).truncatedTo(ChronoUnit.MINUTES);
        List<Datapoint> points = cloudWatch.getMetricStatistics("AWS/S3", metricName,
                List.of(new Dimension("BucketName", bucket), new Dimension("FilterId", filterId)),
                minute, minute.plusSeconds(60), 60, List.of("Sum", "p50"), null, REGION);
        assertTrue(points.size() <= 1, metricName + " has " + points.size() + " datapoints");
        return points.isEmpty() ? null : points.getFirst();
    }

    private static void assertSamples(Datapoint point, double sampleCount, double sum, double minimum,
                                      double maximum, String unit) {
        assertNotNull(point);
        assertAll(
                () -> assertEquals(sampleCount, point.sampleCount(), "SampleCount"),
                () -> assertEquals(sum, point.sum(), "Sum"),
                () -> assertEquals(minimum, point.minimum(), "Minimum"),
                () -> assertEquals(maximum, point.maximum(), "Maximum"),
                () -> assertEquals(unit, point.unit(), "Unit"));
    }
}
