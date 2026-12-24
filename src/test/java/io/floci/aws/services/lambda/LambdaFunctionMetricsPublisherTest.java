package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.lambda.LambdaInvocationActivity.Started;
import io.floci.aws.services.lambda.model.LambdaFunction;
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
 * The AWS/Lambda function metrics as the Lambda developer guide lists them: Invocations, Errors, Throttles, Duration and
 * ConcurrentExecutions, under the dimension sets {@code FunctionName}, {@code FunctionName, Resource},
 * {@code FunctionName, Resource, ExecutedVersion} and none, found by the query an alarm on them runs.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class LambdaFunctionMetricsPublisherTest {

    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "111111111111";

    private LambdaInvocationActivity activity;
    private CloudWatchMetricsService cloudWatch;
    private LambdaFunctionMetricsPublisher publisher;
    private LambdaFunction orders;

    @BeforeEach
    void setUp() {
        RegionResolver resolver = new RegionResolver(REGION, ACCOUNT);
        activity = new LambdaInvocationActivity();
        cloudWatch = new CloudWatchMetricsService(new InMemoryStorageFactory(ACCOUNT), resolver);
        publisher = new LambdaFunctionMetricsPublisher(activity, cloudWatch,
                mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS));
        orders = new LambdaFunction();
        orders.setFunctionName("orders");
        orders.setFunctionArn("arn:aws:lambda:eu-west-1:111111111111:function:orders");
        orders.setVersion("3");
        orders.setTags(Map.of("team", "billing"));
    }

    @Test
    void aFunctionPublishesEachMetricOfTheMinuteUnderItsNameAndItsResource() {
        run(null, false, 30);
        run(null, true, 70);
        activity.throttled(orders, null);
        Instant tick = tick();

        publisher.publish(tick);

        List<Dimension> name = functionName();
        List<Dimension> resource = functionResource("orders");
        for (List<Dimension> dimensions : List.of(name, resource)) {
            assertSamples(datapoint("Invocations", dimensions, tick), 1, 2, "Count");
            assertSamples(datapoint("Errors", dimensions, tick), 1, 1, "Count");
            assertSamples(datapoint("Throttles", dimensions, tick), 1, 1, "Count");
            assertSamples(datapoint("ConcurrentExecutions", dimensions, tick), 1, 1, "Count");
            Datapoint duration = datapoint("Duration", dimensions, tick);
            assertNotNull(duration);
            assertAll(
                    () -> assertEquals(2, duration.sampleCount(), "SampleCount"),
                    () -> assertEquals(100, duration.sum(), "Sum"),
                    () -> assertEquals(30, duration.minimum(), "Minimum"),
                    () -> assertEquals(70, duration.maximum(), "Maximum"),
                    () -> assertEquals(50, duration.average(), "Average"),
                    () -> assertEquals(Map.of("p50", 30.0), duration.extendedStatistics(), "percentile"),
                    () -> assertEquals("Milliseconds", duration.unit(), "Unit"));
        }
    }

    @Test
    void anAliasPublishesUnderTheAliasAndTheVersionItRan() {
        run("live", false, 5);
        Instant tick = tick();

        publisher.publish(tick);

        assertSamples(datapoint("Invocations", functionResource("orders:live"), tick), 1, 1, "Count");
        assertSamples(datapoint("Invocations", List.of(new Dimension("FunctionName", "orders"),
                new Dimension("Resource", "orders:live"), new Dimension("ExecutedVersion", "3")), tick), 1, 1, "Count");
        assertSamples(datapoint("Invocations", functionName(), tick), 1, 1, "Count");
        assertNull(datapoint("Invocations", functionResource("orders"), tick));
    }

    /** What Application Auto Scaling's target tracking reads: the average share of it in use, by alias. */
    @Test
    void anAliasPublishesTheUseOfItsProvisionedConcurrency() {
        activity.released(activity.started(orders, "live", 4, true));
        activity.started(orders, "live", 4, true);
        activity.started(orders, "live", 4, true);
        Instant tick = tick();

        publisher.publish(tick);

        assertEquals((1 + 1 + 2) / 4.0 / 3,
                datapoint("ProvisionedConcurrencyUtilization", functionResource("orders:live"), tick).average(), 1e-9);
        assertEquals(2, datapoint("ProvisionedConcurrentExecutions", functionResource("orders:live"), tick).maximum());
        assertNull(datapoint("ProvisionedConcurrencyUtilization", functionName(), tick));
    }

    @Test
    void theRegionPublishesTheMetricsOfAllItsFunctionsWithNoDimension() {
        run(null, false, 10);
        LambdaFunction billing = new LambdaFunction();
        billing.setFunctionName("billing");
        billing.setFunctionArn("arn:aws:lambda:eu-west-1:111111111111:function:billing");
        Started started = activity.started(billing, null);
        activity.completed(started, true, 20);
        activity.released(started);
        Instant tick = tick();

        publisher.publish(tick);

        assertSamples(datapoint("Invocations", List.of(), tick), 1, 2, "Count");
        assertSamples(datapoint("Errors", List.of(), tick), 1, 1, "Count");
        assertSamples(datapoint("Invocations", List.of(new Dimension("FunctionName", "billing")), tick), 1, 1, "Count");
    }

    @Test
    void anAlarmQueryOnTheFunctionSeesTheMetric() {
        run(null, true, 10);
        Instant tick = tick();
        publisher.publish(tick);
        Instant minute = tick.minusSeconds(30).truncatedTo(ChronoUnit.MINUTES);

        List<Datapoint> points = cloudWatch.getMetricStatistics("AWS/Lambda", "Errors", functionName(),
                minute.minusSeconds(60), minute.plusSeconds(120), 60, List.of("Sum"), null, REGION);

        assertEquals(1, points.size());
        assertEquals(1, points.getFirst().sum());
    }

    @Test
    void aFunctionNothingHappenedToPublishesNothing() {
        run(null, false, 10);
        Instant first = tick();
        publisher.publish(first);
        Instant second = first.plusSeconds(60);

        publisher.publish(second);

        assertNull(datapoint("Invocations", functionName(), second));
        assertNull(datapoint("ConcurrentExecutions", functionName(), second));
    }

    /** An alarm on too few invocations would otherwise go off for a function that runs at the end of a minute. */
    @Test
    void anInvocationStillRunningReportsItsConcurrencyAlone() {
        Started running = activity.started(orders, null);
        Instant first = tick();
        publisher.publish(first);
        Instant second = first.plusSeconds(60);

        publisher.publish(second);

        assertSamples(datapoint("ConcurrentExecutions", functionName(), second), 1, 1, "Count");
        for (Instant tick : List.of(first, second)) {
            for (String metric : List.of("Invocations", "Errors", "Throttles", "Duration")) {
                assertNull(datapoint(metric, functionName(), tick), metric + " of a run that has not ended");
            }
        }
        activity.completed(running, false, 90_000);
        activity.released(running);
        Instant third = second.plusSeconds(60);
        publisher.publish(third);
        assertSamples(datapoint("Invocations", functionName(), third), 1, 1, "Count");
        assertSamples(datapoint("Errors", functionName(), third), 1, 0, "Count");
    }

    @Test
    void aThrottledRequestIsNoInvocation() {
        activity.throttled(orders, null);
        Instant tick = tick();

        publisher.publish(tick);

        assertSamples(datapoint("Throttles", functionName(), tick), 1, 1, "Count");
        assertNull(datapoint("Invocations", functionName(), tick));
        assertNull(datapoint("Errors", functionName(), tick));
    }

    private void run(String qualifier, boolean functionError, long durationMs) {
        Started started = activity.started(orders, qualifier);
        activity.completed(started, functionError, durationMs);
        activity.released(started);
    }

    private static List<Dimension> functionName() {
        return List.of(new Dimension("FunctionName", "orders"));
    }

    private static List<Dimension> functionResource(String resource) {
        return List.of(new Dimension("FunctionName", "orders"), new Dimension("Resource", resource));
    }

    private static Instant tick() {
        return Instant.now().truncatedTo(ChronoUnit.MINUTES).plusSeconds(1);
    }

    /** The datapoint a tick at {@code tick} published, under the minute that had just ended. */
    private Datapoint datapoint(String metricName, List<Dimension> dimensions, Instant tick) {
        Instant minute = tick.minusSeconds(30).truncatedTo(ChronoUnit.MINUTES);
        List<Datapoint> points = cloudWatch.getMetricStatistics("AWS/Lambda", metricName, dimensions, minute,
                minute.plusSeconds(60), 60, List.of("Sum", "p50"), null, REGION);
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
