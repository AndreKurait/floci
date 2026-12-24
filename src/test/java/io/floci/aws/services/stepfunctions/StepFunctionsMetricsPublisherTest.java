package io.floci.aws.services.stepfunctions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.StateMachine;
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
 * The AWS/States execution metrics as the Step Functions developer guide lists them: ExecutionsStarted,
 * ExecutionsSucceeded, ExecutionsFailed, ExecutionsAborted, ExecutionsTimedOut and ExecutionTime, under the dimension
 * sets {@code StateMachineArn}, {@code StateMachineArn, Version}, {@code StateMachineArn, Alias} and none, found by
 * the query an alarm on them runs.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class StepFunctionsMetricsPublisherTest {

    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "111111111111";
    private static final String MACHINE = "arn:aws:states:eu-west-1:111111111111:stateMachine:orders";

    private StepFunctionsExecutionActivity activity;
    private CloudWatchMetricsService cloudWatch;
    private StepFunctionsMetricsPublisher publisher;
    private StateMachine machine;
    private int sequence;

    @BeforeEach
    void setUp() {
        RegionResolver resolver = new RegionResolver(REGION, ACCOUNT);
        activity = new StepFunctionsExecutionActivity();
        cloudWatch = new CloudWatchMetricsService(new InMemoryStorageFactory(ACCOUNT), resolver);
        publisher = new StepFunctionsMetricsPublisher(activity, cloudWatch,
                mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS));
        machine = new StateMachine();
        machine.setStateMachineArn(MACHINE);
        machine.setTags(Map.of("team", "billing"));
    }

    @Test
    void aStateMachinePublishesEachMetricOfTheMinuteUnderItsArn() {
        run("SUCCEEDED", 2, null, null);
        run("FAILED", 4, null, null);
        run("TIMED_OUT", 6, null, null);
        run("ABORTED", 8, null, null);
        Instant tick = tick();

        publisher.publish(tick);

        List<Dimension> arn = stateMachine();
        assertSamples(datapoint("ExecutionsStarted", arn, tick), 1, 4, "Count");
        assertSamples(datapoint("ExecutionsSucceeded", arn, tick), 1, 1, "Count");
        assertSamples(datapoint("ExecutionsFailed", arn, tick), 1, 1, "Count");
        assertSamples(datapoint("ExecutionsTimedOut", arn, tick), 1, 1, "Count");
        assertSamples(datapoint("ExecutionsAborted", arn, tick), 1, 1, "Count");
        Datapoint time = datapoint("ExecutionTime", arn, tick);
        assertNotNull(time);
        assertAll(
                () -> assertEquals(4, time.sampleCount(), "SampleCount"),
                () -> assertEquals(20_000, time.sum(), "Sum"),
                () -> assertEquals(2_000, time.minimum(), "Minimum"),
                () -> assertEquals(8_000, time.maximum(), "Maximum"),
                () -> assertEquals(5_000, time.average(), "Average"),
                () -> assertEquals(Map.of("p50", 4_000.0), time.extendedStatistics(), "percentile"),
                () -> assertEquals("Milliseconds", time.unit(), "Unit"));
    }

    @Test
    void aVersionAndAnAliasPublishUnderTheirOwnDimension() {
        run("SUCCEEDED", 1, MACHINE + ":3", null);
        run("FAILED", 1, MACHINE + ":2", MACHINE + ":live");
        Instant tick = tick();

        publisher.publish(tick);

        assertSamples(datapoint("ExecutionsSucceeded", List.of(new Dimension("StateMachineArn", MACHINE),
                new Dimension("Version", "3")), tick), 1, 1, "Count");
        assertSamples(datapoint("ExecutionsFailed", List.of(new Dimension("StateMachineArn", MACHINE),
                new Dimension("Alias", "live")), tick), 1, 1, "Count");
        assertSamples(datapoint("ExecutionsStarted", stateMachine(), tick), 1, 2, "Count");
    }

    @Test
    void theRegionPublishesTheMetricsOfAllItsStateMachinesWithNoDimension() {
        run("FAILED", 1, null, null);
        StateMachine other = new StateMachine();
        Execution exec = execution(null, null);
        exec.setStateMachineArn("arn:aws:states:eu-west-1:111111111111:stateMachine:billing");
        activity.started(exec, other);
        close(exec, "SUCCEEDED", 1);
        Instant tick = tick();

        publisher.publish(tick);

        assertSamples(datapoint("ExecutionsStarted", List.of(), tick), 1, 2, "Count");
        assertSamples(datapoint("ExecutionsFailed", List.of(), tick), 1, 1, "Count");
        assertSamples(datapoint("ExecutionsSucceeded", List.of(new Dimension("StateMachineArn",
                "arn:aws:states:eu-west-1:111111111111:stateMachine:billing")), tick), 1, 1, "Count");
    }

    @Test
    void anAlarmQueryOnTheStateMachineSeesTheMetric() {
        run("FAILED", 1, null, null);
        Instant tick = tick();
        publisher.publish(tick);
        Instant minute = tick.minusSeconds(30).truncatedTo(ChronoUnit.MINUTES);

        List<Datapoint> points = cloudWatch.getMetricStatistics("AWS/States", "ExecutionsFailed", stateMachine(),
                minute.minusSeconds(60), minute.plusSeconds(120), 60, List.of("Sum"), null, REGION);

        assertEquals(1, points.size());
        assertEquals(1, points.getFirst().sum());
    }

    @Test
    void aStateMachineNothingHappenedToPublishesNothing() {
        run("SUCCEEDED", 1, null, null);
        Instant first = tick();
        publisher.publish(first);
        Instant second = first.plusSeconds(60);

        publisher.publish(second);

        assertNull(datapoint("ExecutionsStarted", stateMachine(), second));
    }

    @Test
    void aMinuteWithNoClosedExecutionHasNoExecutionTime() {
        activity.started(execution(null, null), machine);
        Instant tick = tick();

        publisher.publish(tick);

        assertSamples(datapoint("ExecutionsStarted", stateMachine(), tick), 1, 1, "Count");
        assertSamples(datapoint("ExecutionsFailed", stateMachine(), tick), 1, 0, "Count");
        assertNull(datapoint("ExecutionTime", stateMachine(), tick));
    }

    private void run(String status, double seconds, String versionArn, String aliasArn) {
        Execution exec = execution(versionArn, aliasArn);
        activity.started(exec, machine);
        close(exec, status, seconds);
    }

    private Execution execution(String versionArn, String aliasArn) {
        Execution exec = new Execution();
        exec.setExecutionArn("arn:aws:states:eu-west-1:111111111111:execution:orders:run" + sequence++);
        exec.setStateMachineArn(MACHINE);
        exec.setStateMachineVersionArn(versionArn);
        exec.setStateMachineAliasArn(aliasArn);
        exec.setStatus("RUNNING");
        exec.setStartDate(1_000.0);
        return exec;
    }

    private void close(Execution exec, String status, double seconds) {
        exec.setStatus(status);
        exec.setStopDate(exec.getStartDate() + seconds);
        activity.closed(exec);
    }

    private static List<Dimension> stateMachine() {
        return List.of(new Dimension("StateMachineArn", MACHINE));
    }

    private static Instant tick() {
        return Instant.now().truncatedTo(ChronoUnit.MINUTES).plusSeconds(1);
    }

    /** The datapoint a tick at {@code tick} published, under the minute that had just ended. */
    private Datapoint datapoint(String metricName, List<Dimension> dimensions, Instant tick) {
        Instant minute = tick.minusSeconds(30).truncatedTo(ChronoUnit.MINUTES);
        List<Datapoint> points = cloudWatch.getMetricStatistics("AWS/States", metricName, dimensions, minute,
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
