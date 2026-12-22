package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudwatch.dashboards.CloudWatchDashboardsService;
import io.floci.aws.services.cloudwatch.dashboards.model.Dashboard;
import io.floci.aws.services.cloudwatch.metricstreams.CloudWatchMetricStreamsService;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every write of a metric stream or a dashboard takes the monitor its tag changes hold, so a put cannot copy a
 * resource's tags while a tag write is half done, and a delete or a state change cannot land between a tag write's
 * read and its store write. A tag write is held inside the store; the other write must wait behind it.
 */
class CloudWatchWriterMonitorTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final Map<String, String> SEED = Map.of("env", "prod");
    private static final Map<String, String> TAGGED = Map.of("env", "prod", "owner", "ops");

    enum Writer { PUT_STREAM, DELETE_STREAM, STOP_STREAM, PUT_DASHBOARD, DELETE_DASHBOARD }

    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private final AtomicBoolean armed = new AtomicBoolean();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private CloudWatchMetricStreamsService streams;
    private CloudWatchDashboardsService dashboards;
    private String streamArn;
    private String dashboardArn;

    /** Holds the first write after {@code armed} is set until {@code release}, outside the store's own monitor. */
    private final class Gate<V> extends InMemoryStorage<String, V> {
        @Override
        public void put(String key, V value) {
            if (armed.getAndSet(false)) {
                entered.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS), "the gated write was never released");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
            super.put(key, value);
        }
    }

    @BeforeEach
    void setUp() {
        streams = new CloudWatchMetricStreamsService(new Gate<MetricStream>(), regions);
        dashboards = new CloudWatchDashboardsService(new Gate<Dashboard>(), regions);
        streamArn = streams.putMetricStream(stream(), REGION).getArn();
        dashboardArn = dashboards.putDashboard("tagged", "{\"widgets\":[]}", SEED, REGION).getDashboardArn();
    }

    private static MetricStream stream() {
        MetricStream stream = new MetricStream();
        stream.setName("tagged");
        stream.setFirehoseArn("arn:aws:firehose:" + REGION + ":" + ACCOUNT + ":deliverystream/metrics");
        stream.setRoleArn("arn:aws:iam::" + ACCOUNT + ":role/metric-stream-role");
        stream.setOutputFormat("json");
        stream.setTags(new LinkedHashMap<>(SEED));
        return stream;
    }

    @ParameterizedTest
    @EnumSource(Writer.class)
    void aWriteWaitsForATagWriteInFlight(Writer writer) throws Exception {
        boolean onStream = writer.name().endsWith("STREAM");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            armed.set(true);
            Future<?> tagging = pool.submit(() -> {
                if (onStream) {
                    streams.tagResource(streamArn, Map.of("owner", "ops"), REGION);
                } else {
                    dashboards.tagResource(dashboardArn, Map.of("owner", "ops"), REGION);
                }
            });
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the tag write never reached the store");

            AtomicReference<Thread> thread = new AtomicReference<>();
            Future<?> write = pool.submit(() -> {
                thread.set(Thread.currentThread());
                switch (writer) {
                    case PUT_STREAM -> streams.putMetricStream(updatedStream(), REGION);
                    case DELETE_STREAM -> streams.deleteMetricStream("tagged", REGION);
                    case STOP_STREAM -> streams.stopMetricStreams(List.of("tagged"), REGION);
                    case PUT_DASHBOARD -> dashboards.putDashboard("tagged",
                            "{\"widgets\":[],\"periodOverride\":\"auto\"}", Map.of(), REGION);
                    case DELETE_DASHBOARD -> dashboards.deleteDashboards(List.of("tagged"), REGION);
                }
            });
            awaitBlockedOrDone(thread, write);
            assertFalse(write.isDone(), writer + " ran while a tag write was in flight");

            release.countDown();
            tagging.get(10, TimeUnit.SECONDS);
            write.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        switch (writer) {
            case PUT_STREAM -> assertEquals(TAGGED, streams.listTagsForResource(streamArn, REGION));
            case DELETE_STREAM -> assertThrows(AwsException.class, () -> streams.getMetricStream("tagged", REGION));
            case STOP_STREAM -> {
                assertEquals(MetricStream.STATE_STOPPED, streams.getMetricStream("tagged", REGION).getState());
                assertEquals(TAGGED, streams.listTagsForResource(streamArn, REGION));
            }
            case PUT_DASHBOARD -> assertEquals(TAGGED, dashboards.listTagsForResource(dashboardArn, REGION));
            case DELETE_DASHBOARD -> assertThrows(AwsException.class, () -> dashboards.getDashboard("tagged", REGION));
        }
    }

    private static MetricStream updatedStream() {
        MetricStream stream = stream();
        stream.setOutputFormat("opentelemetry1.0");
        stream.setTags(new LinkedHashMap<>());
        return stream;
    }
}
