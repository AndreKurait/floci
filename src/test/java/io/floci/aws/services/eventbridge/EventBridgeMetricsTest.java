package io.floci.aws.services.eventbridge;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.eventbridge.EventBridgeMetricsActivity.Dimensions;
import io.floci.aws.services.eventbridge.EventBridgeMetricsActivity.Drained;
import io.floci.aws.services.eventbridge.EventBridgeMetricsActivity.Snapshot;
import io.floci.aws.services.eventbridge.model.Rule;
import io.floci.aws.services.eventbridge.model.RuleState;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.redshiftdata.RedshiftTargetAuthorizer;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.ManualClock;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceRoles;
import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What the AWS/Events metrics count when events are put on a bus and when a schedule fires: through the real service,
 * dispatcher and scheduler, with only the delivery to the target scripted.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EventBridgeMetricsTest {

    private static final Instant T0 = Instant.parse("2026-06-15T12:00:00Z");
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String BASE_URL = "http://localhost:4566";
    private static final String ORDERS_PATTERN = "{\"source\":[\"orders\"]}";
    private static final String DEFAULT_RULE = "arn:aws:events:us-east-1:000000000000:rule/orders";
    private static final String CUSTOM_RULE = "arn:aws:events:us-east-1:000000000000:rule/sales/orders";
    private static final String EVERY_MINUTE_CRON = "cron(0/1 * * * ? *)";
    private static final String DEAD_LETTER_QUEUE = "arn:aws:sqs:us-east-1:000000000000:orders-dlq";
    private static final String EVENT = "{\"id\":\"e-1\",\"source\":\"orders\"}";

    private EventBridgeMetricsActivity activity;
    private ManualClock clock;
    private ScriptedInvoker invoker;
    private TargetDispatcher dispatcher;
    private EventBridgeService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        EmulatorConfig config = config();
        activity = new EventBridgeMetricsActivity();
        clock = new ManualClock(T0);
        invoker = new ScriptedInvoker(config);
        dispatcher = new TargetDispatcher(invoker, EventBridgeTargetAccess.withoutIam(config), null, BASE_URL, clock,
                null, activity);
        service = new EventBridgeService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT),
                JacksonConfig.jsonMapper(),
                null,
                dispatcher,
                mock(ReplayDispatcher.class),
                new ResourceGroupsTaggingService(null),
                mock(AppSyncTargetValidator.class),
                mock(Instance.class), allowServiceRoles());
    }

    @Test
    void anEventMatchingARuleCountsItsTriggerItsMatchAndEachTargetInvocation() {
        service.putRule("orders", null, ORDERS_PATTERN, null, RuleState.ENABLED, null, null, null, REGION);
        service.putTargets("orders", null, List.of(target("first"), target("second")), REGION);

        publish(null, "orders");

        Map<String, Drained> drained = drain();
        assertEquals(Map.of(new Dimensions("default", "orders"), new Snapshot(1, 1, 2, 0, 2, 0)),
                drained.get(DEFAULT_RULE).series());
        assertEquals(new Snapshot(1, 0, 2, 0, 2, 0), drained.get("region").series().get(Dimensions.NONE));
        assertEquals(new Snapshot(1, 1, 0, 0), drained.get("region").series().get(new Dimensions("default", null)));
        assertEquals(2, invoker.calls());
    }

    @Test
    void anEventMatchingTwoRulesIsOneMatchedEventOfTheBus() {
        service.putRule("orders", null, ORDERS_PATTERN, null, RuleState.ENABLED, null, null, null, REGION);
        service.putRule("billing", null, ORDERS_PATTERN, null, RuleState.ENABLED, null, null, null, REGION);
        service.putTargets("orders", null, List.of(target("t")), REGION);
        service.putTargets("billing", null, List.of(target("t")), REGION);

        publish(null, "orders");

        Map<Dimensions, Snapshot> region = drain().get("region").series();
        assertEquals(new Snapshot(2, 1, 0, 0), region.get(new Dimensions("default", null)));
        assertEquals(new Snapshot(2, 0, 2, 0, 2, 0), region.get(Dimensions.NONE));
    }

    @Test
    void aRuleOnACustomBusIsCountedUnderItsBusAndName() {
        service.createEventBus("sales", null, null, REGION);
        service.putRule("orders", "sales", ORDERS_PATTERN, null, RuleState.ENABLED, null, null, null, REGION);
        service.putTargets("orders", "sales", List.of(target("t")), REGION);

        publish("sales", "orders");

        Map<String, Drained> drained = drain();
        assertEquals(Map.of(new Dimensions("sales", "orders"), new Snapshot(1, 1, 1, 0, 1, 0)),
                drained.get(CUSTOM_RULE).series());
        assertEquals(new Snapshot(1, 1, 0, 0), drained.get("region").series().get(new Dimensions("sales", null)));
        assertNull(drained.get(DEFAULT_RULE));
    }

    @Test
    void anEventNoRuleMatchesCountsNothing() {
        service.putRule("orders", null, ORDERS_PATTERN, null, RuleState.ENABLED, null, null, null, REGION);
        service.putTargets("orders", null, List.of(target("t")), REGION);

        publish(null, "shipping");

        assertTrue(activity.drain().isEmpty());
    }

    @Test
    void aDisabledRuleCountsNothing() {
        service.putRule("orders", null, ORDERS_PATTERN, null, RuleState.DISABLED, null, null, null, REGION);
        service.putTargets("orders", null, List.of(target("t")), REGION);

        publish(null, "orders");

        assertTrue(activity.drain().isEmpty());
    }

    @Test
    void aMatchedRuleWithoutTargetsIsTriggeredButInvokesNothing() {
        service.putRule("orders", null, ORDERS_PATTERN, null, RuleState.ENABLED, null, null, null, REGION);

        publish(null, "orders");

        assertEquals(new Snapshot(1, 1, 0, 0),
                drain().get(DEFAULT_RULE).series().get(new Dimensions("default", "orders")));
    }

    @Test
    void aDeliveryThatCannotSucceedIsAFailedInvocation() {
        service.putRule("orders", null, ORDERS_PATTERN, null, RuleState.ENABLED, null, null, null, REGION);
        service.putTargets("orders", null, List.of(target("t")), REGION);
        invoker.failWith(new AwsException("ValidationException", "The target rejects the event.", 400));

        publish(null, "orders");

        Map<String, Drained> drained = drain();
        assertEquals(new Snapshot(1, 1, 1, 1, 1, 0),
                drained.get(DEFAULT_RULE).series().get(new Dimensions("default", "orders")));
        assertEquals(new Snapshot(1, 0, 1, 1, 1, 0), drained.get("region").series().get(Dimensions.NONE));
    }

    @Test
    void aRetriedDeliveryThatSucceedsIsOneInvocationOfTwoAttemptsAndNoFailure() {
        service.putRule("orders", null, ORDERS_PATTERN, null, RuleState.ENABLED, null, null, null, REGION);
        service.putTargets("orders", null, List.of(target("t")), REGION);
        invoker.failWith(new AwsException("ServiceUnavailable", "Service is unavailable.", 503));

        publish(null, "orders");
        clock.advance(Duration.ofSeconds(2));
        dispatcher.tick();

        assertEquals(2, invoker.calls());
        assertEquals(new Snapshot(1, 1, 1, 0, 2, 0, 1, 0, 0, 0),
                drain().get(DEFAULT_RULE).series().get(new Dimensions("default", "orders")));
    }

    @Test
    void aThrottledAttemptIsCountedAsThrottledAndItsRetryAsARetry() {
        service.putRule("orders", null, ORDERS_PATTERN, null, RuleState.ENABLED, null, null, null, REGION);
        service.putTargets("orders", null, List.of(target("t")), REGION);
        invoker.failWith(new AwsException("ThrottlingException", "Rate exceeded.", 429));

        publish(null, "orders");
        clock.advance(Duration.ofSeconds(2));
        dispatcher.tick();

        assertEquals(2, invoker.calls());
        Map<String, Drained> drained = drain();
        assertEquals(new Snapshot(1, 1, 1, 0, 2, 0, 1, 1, 0, 0),
                drained.get(DEFAULT_RULE).series().get(new Dimensions("default", "orders")));
        assertEquals(new Snapshot(1, 0, 1, 0, 2, 0, 1, 1, 0, 0), drained.get("region").series().get(Dimensions.NONE));
    }

    @Test
    void anAttemptThatFailsForAnotherReasonIsNotThrottled() {
        service.putRule("orders", null, ORDERS_PATTERN, null, RuleState.ENABLED, null, null, null, REGION);
        service.putTargets("orders", null, List.of(target("t")), REGION);
        invoker.failWith(new AwsException("ServiceUnavailable", "Service is unavailable.", 503));

        publish(null, "orders");

        assertEquals(0, drain().get(DEFAULT_RULE).series().get(new Dimensions("default", "orders")).throttledRules());
    }

    @Test
    void aDeliveryOutOfRetriesIsOneInvocationOfTwoAttemptsAndOneFailure() {
        service.putRule("orders", null, ORDERS_PATTERN, null, RuleState.ENABLED, null, null, null, REGION);
        Target target = target("t");
        target.setRetryPolicy(new Target.RetryPolicy(1, 3600));
        service.putTargets("orders", null, List.of(target), REGION);
        AwsException unavailable = new AwsException("ServiceUnavailable", "Service is unavailable.", 503);
        invoker.failWith(unavailable, unavailable);

        publish(null, "orders");
        clock.advance(Duration.ofSeconds(2));
        dispatcher.tick();
        clock.advance(Duration.ofSeconds(3600));
        dispatcher.tick();

        assertEquals(2, invoker.calls());
        assertEquals(new Snapshot(1, 1, 1, 1, 2, 0, 1, 0, 0, 0),
                drain().get(DEFAULT_RULE).series().get(new Dimensions("default", "orders")));
    }

    @Test
    void anEventSentToTheDeadLetterQueueIsADeadLetterInvocation() {
        SqsService queues = mock(SqsService.class);
        TargetDispatcher withQueue = dispatcherWith(queues);
        Target target = target("t");
        target.setRetryPolicy(new Target.RetryPolicy(1, 3600));
        target.setDeadLetterConfig(new Target.DeadLetterConfig(DEAD_LETTER_QUEUE));
        AwsException unavailable = new AwsException("ServiceUnavailable", "Service is unavailable.", 503);
        invoker.failWith(unavailable, unavailable);

        withQueue.dispatch(DEFAULT_RULE, target, EVENT, REGION, () -> List.of(target));
        clock.advance(Duration.ofSeconds(2));
        withQueue.tick();

        verify(queues).sendMessage(eq(BASE_URL + "/000000000000/orders-dlq"), eq(EVENT), isNull(), isNull(), isNull(),
                anyMap(), eq(REGION));
        Map<String, Drained> drained = drain();
        assertEquals(new Snapshot(0, 0, 1, 1, 2, 1, 1, 0, 1, 0),
                drained.get(DEFAULT_RULE).series().get(new Dimensions("default", "orders")));
        assertEquals(new Snapshot(0, 0, 1, 1, 2, 1, 1, 0, 0, 0), drained.get("region").series().get(Dimensions.NONE));
    }

    @Test
    void aDeadLetterQueueThatTakesNothingIsNotADeadLetterInvocation() {
        SqsService queues = mock(SqsService.class);
        when(queues.sendMessage(anyString(), anyString(), isNull(), any(), any(), anyMap(), anyString()))
                .thenThrow(new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                        "The specified queue does not exist.", 400));
        TargetDispatcher withQueue = dispatcherWith(queues);
        Target target = target("t");
        target.setDeadLetterConfig(new Target.DeadLetterConfig(DEAD_LETTER_QUEUE));
        invoker.failWith(new AwsException("ValidationException", "The target rejects the event.", 400));

        withQueue.dispatch(DEFAULT_RULE, target, EVENT, REGION, () -> List.of(target));

        assertEquals(new Snapshot(0, 0, 1, 1, 1, 0, 0, 0, 0, 1),
                drain().get(DEFAULT_RULE).series().get(new Dimensions("default", "orders")));
    }

    @Test
    void clearingTheServiceForgetsTheCounts() {
        service.putRule("orders", null, ORDERS_PATTERN, null, RuleState.ENABLED, null, null, null, REGION);
        service.putTargets("orders", null, List.of(target("t")), REGION);
        publish(null, "orders");

        dispatcher.clear();

        assertTrue(activity.drain().isEmpty());
    }

    @Test
    void aScheduleFiringTriggersTheRuleAndInvokesItsTargetWithoutMatchingAnEvent() {
        Vertx vertx = mock(Vertx.class);
        ArgumentCaptor<Handler<Long>> fire = timerHandlerCaptor();
        when(vertx.setTimer(anyLong(), fire.capture())).thenReturn(1L, 2L);
        EmulatorConfig config = config();
        RuleScheduler scheduler = new RuleScheduler(vertx, config, JacksonConfig.jsonMapper(), dispatcher,
                Clock.fixed(T0.plusSeconds(59), ZoneOffset.UTC));
        Rule rule = service.putRule("timer", null, null, EVERY_MINUTE_CRON, RuleState.ENABLED, null, null, null,
                REGION);
        Target target = target("t");
        scheduler.startScheduler(rule.getArn(), EVERY_MINUTE_CRON,
                () -> new RuleScheduler.ScheduleData(rule, List.of(target)));

        fire.getValue().handle(1L);

        assertEquals(1, invoker.calls());
        Map<String, Drained> drained = drain();
        assertEquals(Map.of(new Dimensions("default", "timer"), new Snapshot(1, 0, 1, 0, 1, 0)),
                drained.get(rule.getArn()).series());
        assertEquals(new Snapshot(1, 0, 1, 0, 1, 0), drained.get("region").series().get(Dimensions.NONE));
        assertEquals(new Snapshot(1, 0, 0, 0), drained.get("region").series().get(new Dimensions("default", null)));
    }

    private void publish(String busName, String source) {
        Map<String, Object> entry = new HashMap<>();
        entry.put("Source", source);
        entry.put("DetailType", "OrderPlaced");
        entry.put("Detail", "{}");
        if (busName != null) {
            entry.put("EventBusName", busName);
        }
        assertEquals(0, service.putEvents(List.of(entry), REGION).failedCount());
    }

    /** The tick's series by rule ARN, and the Region's under {@code region}. */
    private Map<String, Drained> drain() {
        Map<String, Drained> byRule = new HashMap<>();
        for (Drained drained : activity.drain()) {
            byRule.put(drained.subject().ruleArn() == null ? "region" : drained.subject().ruleArn(), drained);
        }
        return byRule;
    }

    /** The dispatcher the service uses, with the queues a dead-letter queue is sent to. */
    private TargetDispatcher dispatcherWith(SqsService queues) {
        return new TargetDispatcher(invoker, EventBridgeTargetAccess.withoutIam(config()), queues, BASE_URL, clock,
                null, activity);
    }

    private static Target target(String id) {
        return new Target(id, "arn:aws:sqs:us-east-1:000000000000:queue-" + id, null, null);
    }

    private static EmulatorConfig config() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.baseUrl()).thenReturn(BASE_URL);
        return config;
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Handler<Long>> timerHandlerCaptor() {
        return ArgumentCaptor.forClass(Handler.class);
    }

    /** Delivers to no target: each call succeeds unless a failure was scripted for it. */
    private static final class ScriptedInvoker extends EventBridgeInvoker {

        private final Queue<RuntimeException> failures = new ArrayDeque<>();
        private final AtomicInteger calls = new AtomicInteger();

        ScriptedInvoker(EmulatorConfig config) {
            super(null, null, null, allowing(RedshiftTargetAuthorizer.class), JacksonConfig.jsonMapper(), config);
        }

        void failWith(RuntimeException... errors) {
            failures.addAll(List.of(errors));
        }

        int calls() {
            return calls.get();
        }

        @Override
        public void invokeTarget(Target target, String eventJson, String region, String ruleArn,
                                 Instant receivedAt) {
            calls.incrementAndGet();
            RuntimeException failure = failures.poll();
            if (failure != null) {
                throw failure;
            }
        }
    }
}
