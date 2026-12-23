package io.floci.aws.services.eventbridge;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.eventbridge.model.Rule;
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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * The AWS/Events metrics as the EventBridge user guide lists them: TriggeredRules, MatchedEvents, Invocations,
 * FailedInvocations, InvocationAttempts, DeadLetterInvocations, RetryInvocationAttempts, ThrottledRules,
 * InvocationsSentToDlq and InvocationsFailedToBeSentToDlq, under the {@code RuleName} dimension for a rule on the
 * default event bus, {@code EventBusName} with {@code RuleName} for a rule on a custom one, {@code EventBusName} for
 * the bus and none for the account's Region, found by the query an alarm on them runs.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EventBridgeMetricsPublisherTest {

    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "111111111111";
    private static final String DEFAULT_RULE = "arn:aws:events:eu-west-1:111111111111:rule/orders";
    private static final String CUSTOM_RULE = "arn:aws:events:eu-west-1:111111111111:rule/sales/orders";

    private EventBridgeMetricsActivity activity;
    private CloudWatchMetricsService cloudWatch;
    private EventBridgeMetricsPublisher publisher;

    @BeforeEach
    void setUp() {
        RegionResolver resolver = new RegionResolver(REGION, ACCOUNT);
        activity = new EventBridgeMetricsActivity();
        cloudWatch = new CloudWatchMetricsService(new InMemoryStorageFactory(ACCOUNT), resolver);
        publisher = new EventBridgeMetricsPublisher(activity, cloudWatch,
                mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS));
    }

    @Test
    void aRuleOnTheDefaultBusPublishesAllFourMetricsUnderItsName() {
        Rule rule = rule(DEFAULT_RULE);
        activity.ruleMatched(rule);
        activity.ruleMatched(rule);
        activity.invoked(DEFAULT_RULE);
        activity.invoked(DEFAULT_RULE);
        activity.invoked(DEFAULT_RULE);
        activity.failed(DEFAULT_RULE);
        Instant tick = tick();

        publisher.publish(tick);

        List<Dimension> name = List.of(new Dimension("RuleName", "orders"));
        assertSum(datapoint("TriggeredRules", name, tick), 2);
        assertSum(datapoint("MatchedEvents", name, tick), 2);
        assertSum(datapoint("Invocations", name, tick), 3);
        assertSum(datapoint("FailedInvocations", name, tick), 1);
    }

    @Test
    void aRulePublishesItsInvocationAttemptsAndDeadLetterInvocationsUnderItsName() {
        activity.invoked(DEFAULT_RULE);
        activity.attempted(DEFAULT_RULE);
        activity.attempted(DEFAULT_RULE);
        activity.attempted(DEFAULT_RULE);
        activity.failed(DEFAULT_RULE);
        activity.deadLettered(DEFAULT_RULE);
        Instant tick = tick();

        publisher.publish(tick);

        List<Dimension> name = List.of(new Dimension("RuleName", "orders"));
        assertSum(datapoint("InvocationAttempts", name, tick), 3);
        assertSum(datapoint("DeadLetterInvocations", name, tick), 1);
    }

    @Test
    void aRuleThatNeverReachedItsDeadLetterQueuePublishesZeroDeadLetterInvocations() {
        activity.invoked(CUSTOM_RULE);
        activity.attempted(CUSTOM_RULE);
        Instant tick = tick();

        publisher.publish(tick);

        List<Dimension> busAndName = List.of(new Dimension("EventBusName", "sales"),
                new Dimension("RuleName", "orders"));
        assertSum(datapoint("InvocationAttempts", busAndName, tick), 1);
        assertSum(datapoint("DeadLetterInvocations", busAndName, tick), 0);
    }

    @Test
    void theRegionPublishesTheAttemptsAndDeadLetterInvocationsOfAllItsRulesAndAnEventBusPublishesNeither() {
        activity.ruleMatched(rule(DEFAULT_RULE));
        activity.attempted(DEFAULT_RULE);
        activity.attempted(CUSTOM_RULE);
        activity.attempted(CUSTOM_RULE);
        activity.deadLettered(CUSTOM_RULE);
        Instant tick = tick();

        publisher.publish(tick);

        assertSum(datapoint("InvocationAttempts", List.of(), tick), 3);
        assertSum(datapoint("DeadLetterInvocations", List.of(), tick), 1);
        List<Dimension> bus = List.of(new Dimension("EventBusName", "default"));
        assertNull(datapoint("InvocationAttempts", bus, tick));
        assertNull(datapoint("DeadLetterInvocations", bus, tick));
    }

    @Test
    void aRulePublishesItsRetriesAndThrottledAttemptsUnderItsNameAndForTheRegion() {
        activity.attempted(DEFAULT_RULE);
        activity.retried(DEFAULT_RULE);
        activity.retried(DEFAULT_RULE);
        activity.throttled(DEFAULT_RULE);
        activity.retried(CUSTOM_RULE);
        Instant tick = tick();

        publisher.publish(tick);

        List<Dimension> name = List.of(new Dimension("RuleName", "orders"));
        assertSum(datapoint("RetryInvocationAttempts", name, tick), 2);
        assertSum(datapoint("ThrottledRules", name, tick), 1);
        assertSum(datapoint("RetryInvocationAttempts", List.of(), tick), 3);
        assertSum(datapoint("ThrottledRules", List.of(), tick), 1);
        assertNull(datapoint("RetryInvocationAttempts", List.of(new Dimension("EventBusName", "default")), tick));
    }

    @Test
    void aRulePublishesTheEventsSentToItsDeadLetterQueueAndTheOnesNotSentUnderItsNameOnly() {
        activity.attempted(CUSTOM_RULE);
        activity.sentToDlq(CUSTOM_RULE);
        activity.sentToDlq(CUSTOM_RULE);
        activity.failedToBeSentToDlq(CUSTOM_RULE);
        Instant tick = tick();

        publisher.publish(tick);

        List<Dimension> busAndName = List.of(new Dimension("EventBusName", "sales"),
                new Dimension("RuleName", "orders"));
        assertSum(datapoint("InvocationsSentToDlq", busAndName, tick), 2);
        assertSum(datapoint("InvocationsFailedToBeSentToDlq", busAndName, tick), 1);
        assertNull(datapoint("InvocationsSentToDlq", List.of(), tick));
        assertNull(datapoint("InvocationsFailedToBeSentToDlq", List.of(), tick));
    }

    @Test
    void theRetryThrottleAndDeadLetterQueueMetricsAreLeftOutOfAMinuteWhereTheyAreZero() {
        activity.invoked(DEFAULT_RULE);
        activity.attempted(DEFAULT_RULE);
        Instant tick = tick();

        publisher.publish(tick);

        List<Dimension> name = List.of(new Dimension("RuleName", "orders"));
        assertSum(datapoint("InvocationAttempts", name, tick), 1);
        assertNull(datapoint("RetryInvocationAttempts", name, tick));
        assertNull(datapoint("ThrottledRules", name, tick));
        assertNull(datapoint("InvocationsSentToDlq", name, tick));
        assertNull(datapoint("InvocationsFailedToBeSentToDlq", name, tick));
    }

    @Test
    void anAlarmQueryOnTheDeadLetterInvocationsOfTheRuleSeesTheMetric() {
        activity.attempted(DEFAULT_RULE);
        activity.deadLettered(DEFAULT_RULE);
        Instant tick = tick();
        publisher.publish(tick);
        Instant minute = tick.minusSeconds(30).truncatedTo(ChronoUnit.MINUTES);

        List<Datapoint> points = cloudWatch.getMetricStatistics("AWS/Events", "DeadLetterInvocations",
                List.of(new Dimension("RuleName", "orders")), minute.minusSeconds(60), minute.plusSeconds(120), 60,
                List.of("Sum"), null, REGION);

        assertEquals(1, points.size());
        assertEquals(1, points.getFirst().sum());
    }

    @Test
    void aRuleOnACustomBusPublishesUnderItsBusAndName() {
        activity.ruleMatched(rule(CUSTOM_RULE));
        activity.invoked(CUSTOM_RULE);
        Instant tick = tick();

        publisher.publish(tick);

        List<Dimension> busAndName = List.of(new Dimension("EventBusName", "sales"),
                new Dimension("RuleName", "orders"));
        assertSum(datapoint("TriggeredRules", busAndName, tick), 1);
        assertSum(datapoint("MatchedEvents", busAndName, tick), 1);
        assertSum(datapoint("Invocations", busAndName, tick), 1);
        assertSum(datapoint("FailedInvocations", busAndName, tick), 0);
        assertNull(datapoint("TriggeredRules", List.of(new Dimension("RuleName", "orders")), tick));
    }

    @Test
    void anEventBusPublishesItsTriggeredRulesAndMatchedEventsOnly() {
        Rule first = rule(CUSTOM_RULE);
        Rule second = rule("arn:aws:events:eu-west-1:111111111111:rule/sales/billing");
        activity.ruleMatched(first);
        activity.ruleMatched(second);
        activity.eventMatched(first);
        Instant tick = tick();

        publisher.publish(tick);

        List<Dimension> bus = List.of(new Dimension("EventBusName", "sales"));
        assertSum(datapoint("TriggeredRules", bus, tick), 2);
        assertSum(datapoint("MatchedEvents", bus, tick), 1);
        assertNull(datapoint("Invocations", bus, tick));
        assertNull(datapoint("FailedInvocations", bus, tick));
    }

    @Test
    void theDefaultBusPublishesItsOwnSeriesToo() {
        Rule rule = rule(DEFAULT_RULE);
        activity.ruleMatched(rule);
        activity.eventMatched(rule);
        Instant tick = tick();

        publisher.publish(tick);

        List<Dimension> bus = List.of(new Dimension("EventBusName", "default"));
        assertSum(datapoint("TriggeredRules", bus, tick), 1);
        assertSum(datapoint("MatchedEvents", bus, tick), 1);
    }

    @Test
    void theRegionPublishesTriggeredRulesInvocationsAndFailedInvocationsOfAllItsRulesWithNoDimension() {
        activity.ruleMatched(rule(DEFAULT_RULE));
        activity.ruleMatched(rule(CUSTOM_RULE));
        activity.invoked(DEFAULT_RULE);
        activity.invoked(CUSTOM_RULE);
        activity.failed(CUSTOM_RULE);
        Instant tick = tick();

        publisher.publish(tick);

        assertSum(datapoint("TriggeredRules", List.of(), tick), 2);
        assertSum(datapoint("Invocations", List.of(), tick), 2);
        assertSum(datapoint("FailedInvocations", List.of(), tick), 1);
        assertNull(datapoint("MatchedEvents", List.of(), tick));
    }

    @Test
    void aScheduledRulePublishesTriggeredRulesAndNoMatchedEvents() {
        activity.scheduleFired(rule(DEFAULT_RULE));
        Instant tick = tick();

        publisher.publish(tick);

        List<Dimension> name = List.of(new Dimension("RuleName", "orders"));
        assertSum(datapoint("TriggeredRules", name, tick), 1);
        assertSum(datapoint("MatchedEvents", name, tick), 0);
    }

    @Test
    void anAlarmQueryOnTheRuleSeesTheMetric() {
        activity.invoked(DEFAULT_RULE);
        activity.failed(DEFAULT_RULE);
        Instant tick = tick();
        publisher.publish(tick);
        Instant minute = tick.minusSeconds(30).truncatedTo(ChronoUnit.MINUTES);

        List<Datapoint> points = cloudWatch.getMetricStatistics("AWS/Events", "FailedInvocations",
                List.of(new Dimension("RuleName", "orders")), minute.minusSeconds(60), minute.plusSeconds(120), 60,
                List.of("Sum"), null, REGION);

        assertEquals(1, points.size());
        assertEquals(1, points.getFirst().sum());
    }

    @Test
    void aRuleNothingHappenedToPublishesNothing() {
        activity.invoked(DEFAULT_RULE);
        Instant first = tick();
        publisher.publish(first);
        Instant second = first.plusSeconds(60);

        publisher.publish(second);

        assertNull(datapoint("Invocations", List.of(new Dimension("RuleName", "orders")), second));
    }

    private static Rule rule(String arn) {
        Rule rule = new Rule();
        rule.setArn(arn);
        return rule;
    }

    private static Instant tick() {
        return Instant.now().truncatedTo(ChronoUnit.MINUTES).plusSeconds(1);
    }

    /** The datapoint a tick at {@code tick} published, under the minute that had just ended. */
    private Datapoint datapoint(String metricName, List<Dimension> dimensions, Instant tick) {
        Instant minute = tick.minusSeconds(30).truncatedTo(ChronoUnit.MINUTES);
        List<Datapoint> points = cloudWatch.getMetricStatistics("AWS/Events", metricName, dimensions, minute,
                minute.plusSeconds(60), 60, List.of("Sum"), null, REGION);
        assertTrue(points.size() <= 1, metricName + " has " + points.size() + " datapoints");
        return points.isEmpty() ? null : points.getFirst();
    }

    private static void assertSum(Datapoint point, double sum) {
        assertNotNull(point);
        assertAll(
                () -> assertEquals(1, point.sampleCount(), "SampleCount"),
                () -> assertEquals(sum, point.sum(), "Sum"),
                () -> assertEquals("Count", point.unit(), "Unit"));
    }
}
