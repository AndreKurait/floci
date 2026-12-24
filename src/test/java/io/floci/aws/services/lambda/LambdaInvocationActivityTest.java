package io.floci.aws.services.lambda;

import io.floci.aws.services.cloudwatch.metrics.MetricSamples;
import io.floci.aws.services.lambda.LambdaInvocationActivity.Dimensions;
import io.floci.aws.services.lambda.LambdaInvocationActivity.Drained;
import io.floci.aws.services.lambda.LambdaInvocationActivity.Snapshot;
import io.floci.aws.services.lambda.LambdaInvocationActivity.Started;
import io.floci.aws.services.lambda.model.LambdaFunction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the function invocations did within a tick, kept for the function, for the version or alias it was invoked by,
 * for the version an alias ran, and for all the functions of the Region.
 */
class LambdaInvocationActivityTest {

    private static final Dimensions FUNCTION = Dimensions.NONE;
    private static final Dimensions UNQUALIFIED = new Dimensions("orders", null);
    private static final Dimensions LIVE_ALIAS = new Dimensions("orders:live", null);
    private static final Dimensions LIVE_ALIAS_VERSION = new Dimensions("orders:live", "3");
    private static final Dimensions VERSION = new Dimensions("orders:3", null);

    private LambdaInvocationActivity activity;
    private LambdaFunction orders;

    @BeforeEach
    void setUp() {
        activity = new LambdaInvocationActivity();
        orders = function("orders", "3");
    }

    @Test
    void aFunctionsInvocationsErrorsAndDurationsAreCountedUnderTheFunctionAndItsResource() {
        run(orders, null, false, 40);
        run(orders, null, true, 100);
        run(orders, null, false, 10);

        Drained function = functionOf(activity.drain(), "orders");

        Snapshot own = function.series().get(FUNCTION);
        assertEquals(3, own.invocations());
        assertEquals(1, own.errors());
        assertEquals(0, own.throttles());
        assertEquals(3, own.durations().count());
        assertEquals(150, own.durations().sum());
        assertEquals(3, function.series().get(UNQUALIFIED).invocations());
        assertEquals(2, function.series().size());
        assertEquals("arn:aws:lambda:eu-west-1:111111111111:function:orders", function.arn());
        assertEquals(Map.of("team", "billing"), function.tags());
    }

    @Test
    void anAliasInvocationAddsTheAliasAndTheVersionTheAliasRan() {
        run(orders, "live", false, 5);

        Drained function = functionOf(activity.drain(), "orders");

        assertEquals(Set.of(FUNCTION, LIVE_ALIAS, LIVE_ALIAS_VERSION), function.series().keySet());
        assertEquals(1, function.series().get(LIVE_ALIAS).invocations());
        assertEquals(1, function.series().get(LIVE_ALIAS_VERSION).invocations());
        assertNull(function.series().get(UNQUALIFIED));
    }

    @Test
    void aVersionInvocationHasNoExecutedVersionSeriesOfItsOwn() {
        run(orders, "3", false, 5);

        Drained function = functionOf(activity.drain(), "orders");

        assertEquals(1, function.series().get(VERSION).invocations());
        assertEquals(2, function.series().size());
    }

    @Test
    void theRegionCountsEveryFunctionOfTheAccount() {
        run(orders, null, false, 1);
        run(function("billing", "1"), null, true, 1);

        Drained region = activity.drain().stream()
                .filter(drained -> drained.subject().functionName() == null).findFirst().orElseThrow();

        assertEquals("111111111111", region.subject().accountId());
        assertEquals("eu-west-1", region.subject().region());
        Snapshot all = region.series().get(Dimensions.NONE);
        assertEquals(2, all.invocations());
        assertEquals(1, all.errors());
        assertEquals(1, region.series().size());
    }

    @Test
    void aThrottledRequestIsCountedWithoutAnInvocation() {
        activity.throttled(orders, null);

        Snapshot own = functionOf(activity.drain(), "orders").series().get(FUNCTION);

        assertEquals(1, own.throttles());
        assertEquals(0, own.invocations());
        assertEquals(0, own.durations().count());
    }

    @Test
    void aRunWithAnUnknownDurationCountsWithoutADurationSample() {
        run(orders, null, false, -1);

        Snapshot own = functionOf(activity.drain(), "orders").series().get(FUNCTION);

        assertEquals(1, own.invocations());
        assertEquals(0, own.durations().count());
    }

    /** Two environments are configured: the first two invocations use them, and the third finds both in use. */
    @Test
    void anAliasWithProvisionedConcurrencyCountsWhatUsesItAtEachInvocation() {
        Started first = activity.started(orders, "live", 2, true);
        activity.started(orders, "live", 2, true);
        activity.started(orders, "live", 2, false);
        activity.released(first);
        activity.started(orders, "live", 2, true);

        Map<Dimensions, Snapshot> series = functionOf(activity.drain(), "orders").series();

        Map<String, MetricSamples> provisioned = series.get(LIVE_ALIAS).provisioned();
        assertEquals(Set.of("ProvisionedConcurrencyInvocations", "ProvisionedConcurrencySpilloverInvocations",
                "ProvisionedConcurrentExecutions", "ProvisionedConcurrencyUtilization"), provisioned.keySet());
        assertEquals(3, provisioned.get("ProvisionedConcurrencyInvocations").sum());
        assertEquals(1, provisioned.get("ProvisionedConcurrencySpilloverInvocations").sum());
        assertEquals(1 + 2 + 2 + 2, provisioned.get("ProvisionedConcurrentExecutions").sum());
        assertEquals(0.5 + 1 + 1 + 1, provisioned.get("ProvisionedConcurrencyUtilization").sum());
        assertEquals(4, provisioned.get("ProvisionedConcurrencyUtilization").count());
        assertEquals(Map.of(), series.get(FUNCTION).provisioned());
        assertEquals(Map.of(), series.get(LIVE_ALIAS_VERSION).provisioned());
    }

    @Test
    void anAliasWithoutProvisionedConcurrencyHasNoneOfItsMetrics() {
        activity.started(orders, "live", 0, false);

        assertEquals(Map.of(), functionOf(activity.drain(), "orders").series().get(LIVE_ALIAS).provisioned());
    }

    @Test
    void concurrencyIsTheMostInvocationsThatRanAtOnceAndAnInvocationInFlightCarriesOver() {
        Started first = activity.started(orders, null);
        Started second = activity.started(orders, null);
        activity.completed(first, false, 1);
        activity.released(first);
        Started third = activity.started(orders, null);

        Snapshot tick = functionOf(activity.drain(), "orders").series().get(FUNCTION);
        assertEquals(2, tick.concurrent());

        activity.completed(second, false, 1);
        activity.released(second);
        Snapshot next = functionOf(activity.drain(), "orders").series().get(FUNCTION);
        assertEquals(2, next.concurrent(), "two ran at the start of the tick, so the peak is two");
        assertEquals(1, next.invocations());

        activity.completed(third, false, 1);
        activity.released(third);
        Snapshot last = functionOf(activity.drain(), "orders").series().get(FUNCTION);
        assertEquals(1, last.concurrent());
        assertEquals(1, last.invocations());
    }

    @Test
    void aFunctionThatWentQuietIsForgotten() {
        run(orders, "live", false, 1);
        assertNotNull(functionOf(activity.drain(), "orders"));

        assertEquals(List.of(), activity.drain());
    }

    @Test
    void aRunningInvocationKeepsItsSeriesAfterAQuietTick() {
        Started running = activity.started(orders, null);
        activity.drain();

        Snapshot own = functionOf(activity.drain(), "orders").series().get(FUNCTION);

        assertEquals(1, own.concurrent());
        assertEquals(0, own.invocations());
        activity.released(running);
    }

    @Test
    void releasingAnInvocationThatNeverStartedDoesNotGoNegative() {
        Started never = new Started(LambdaInvocationActivity.seriesOf(orders, null), null);
        activity.released(never);

        assertTrue(activity.drain().isEmpty());
    }

    private void run(LambdaFunction fn, String qualifier, boolean functionError, long durationMs) {
        Started started = activity.started(fn, qualifier);
        activity.completed(started, functionError, durationMs);
        activity.released(started);
    }

    private static Drained functionOf(List<Drained> drained, String name) {
        return drained.stream().filter(each -> name.equals(each.subject().functionName())).findFirst().orElseThrow();
    }

    private static LambdaFunction function(String name, String version) {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName(name);
        fn.setFunctionArn("arn:aws:lambda:eu-west-1:111111111111:function:" + name);
        fn.setVersion(version);
        fn.setTags(Map.of("team", "billing"));
        return fn;
    }
}
