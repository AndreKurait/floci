package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.TestTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CfnResourceSignalsTest {
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private final CfnResourceSignals signals = new CfnResourceSignals();
    private final List<String> events = new ArrayList<>();
    private final TestTime time = TestTime.create();
    private final CfnResourceSignals timed = new CfnResourceSignals(
            (completion, timeoutNanos) -> time.get(completion, Duration.ofNanos(timeoutNanos)));

    @Test
    void signalsReceivedDuringProvisioningSurviveUntilTheWaitStarts() throws Exception {
        CfnResourceSignals.Pending pending = begin("""
                {"ResourceSignal":{"Count":2,"Timeout":"PT1S"}}
                """);
        signals.signal("stack", "Compute", "first", "SUCCESS", events::add);
        signals.signal("stack", "Compute", "first", "SUCCESS", events::add);
        signals.signal("stack", "Compute", "second", "SUCCESS", events::add);
        assertEquals(2, events.size());
        assertTrue(events.getLast().contains("2 of 2"));
        assertNull(pending.await());
        signals.finish("stack", "Compute", pending);
        assertThrows(AwsException.class, () ->
                signals.signal("stack", "Compute", "late", "SUCCESS", events::add));
    }

    @Test
    void timeoutStartsAfterProvisioningAndReportsTheObservedCount() throws Exception {
        CfnResourceSignals.Pending pending = beginOnTimeline("""
                {"ResourceSignal":{"Count":2,"Timeout":"PT15M"}}
                """);
        time.advance(Duration.ofMinutes(16));
        timed.signal("stack", "Compute", "first", "SUCCESS", events::add);

        FutureTask<String> outcome = startWaiting(pending);
        Instant deadline = time.now().plus(Duration.ofMinutes(15));
        time.advance(Duration.ofMinutes(15).minusNanos(1));
        assertEquals(Optional.of(deadline), time.nextDue());
        assertFalse(outcome.isDone());

        time.advance(Duration.ofNanos(1));
        assertEquals("ResourceSignal timed out after PT15M: received 1 of 2 required success signals.",
                outcome.get(10, TimeUnit.SECONDS));
        assertEquals(deadline, time.now());
    }

    @Test
    void anUnsetTimeoutWaitsTheDefaultFiveMinutes() throws Exception {
        CfnResourceSignals.Pending pending = beginOnTimeline("{\"ResourceSignal\":{}}");

        FutureTask<String> outcome = startWaiting(pending);
        Instant deadline = time.now().plus(Duration.ofMinutes(5));
        time.advance(Duration.ofMinutes(5).minusNanos(1));
        assertEquals(Optional.of(deadline), time.nextDue());
        assertFalse(outcome.isDone());

        time.advance(Duration.ofNanos(1));
        assertEquals("ResourceSignal timed out after PT5M: received 0 of 1 required success signals.",
                outcome.get(10, TimeUnit.SECONDS));
    }

    @Test
    void aSignalJustBeforeTheDeadlineCompletesTheWaitAndALateOneIsIgnored() throws Exception {
        CfnResourceSignals.Pending onTime = beginOnTimeline("""
                {"ResourceSignal":{"Timeout":"PT12H"}}
                """);
        FutureTask<String> succeeded = startWaiting(onTime);
        time.advance(Duration.ofHours(12).minusNanos(1));
        timed.signal("stack", "Compute", "first", "SUCCESS", events::add);
        assertNull(succeeded.get(10, TimeUnit.SECONDS));
        assertEquals(1, events.size());
        assertEquals(0, time.waiters());
        timed.finish("stack", "Compute", onTime);

        CfnResourceSignals.Pending late = beginOnTimeline("""
                {"ResourceSignal":{"Timeout":"PT12H"}}
                """);
        FutureTask<String> expired = startWaiting(late);
        time.advance(Duration.ofHours(12));
        assertTrue(expired.get(10, TimeUnit.SECONDS).startsWith("ResourceSignal timed out after PT12H"));
        timed.signal("stack", "Compute", "second", "SUCCESS", events::add);
        assertEquals(1, events.size());
    }

    @Test
    void failureIsPublishedBeforeTheWaitIsReleased() throws Exception {
        CfnResourceSignals.Pending pending = begin("{\"ResourceSignal\":{}}");
        signals.signal("stack", "Compute", "failed", "FAILURE", events::add);
        assertEquals(1, events.size());
        assertEquals(events.getFirst(), pending.await());
    }

    @Test
    void interruptionRetiresTheWaitBeforeALateSignalCanPublishAnEvent() throws Exception {
        CfnResourceSignals.Pending pending = begin("{\"ResourceSignal\":{}}");
        Thread.currentThread().interrupt();
        try {
            assertTrue(pending.await().startsWith("Interrupted"));
            assertTrue(Thread.currentThread().isInterrupted());
            signals.signal("stack", "Compute", "late", "SUCCESS", events::add);
            assertTrue(events.isEmpty());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void percentageRoundsUpAndCountsDistinctSignals() throws Exception {
        CfnResourceSignals.Pending pending = signals.begin("stack", "Compute", "AWS::AutoScaling::AutoScalingGroup",
                JSON.readTree("""
                        {"AutoScalingCreationPolicy":{"MinSuccessfulInstancesPercent":50},
                         "ResourceSignal":{"Timeout":"PT1S"}}
                        """), JSON.readTree("{\"DesiredCapacity\":5}"));
        signals.signal("stack", "Compute", "first", "SUCCESS", events::add);
        signals.signal("stack", "Compute", "first", "SUCCESS", events::add);
        signals.signal("stack", "Compute", "second", "SUCCESS", events::add);
        assertTrue(events.getLast().contains("2 of 3"));
        signals.signal("stack", "Compute", "third", "SUCCESS", events::add);
        assertNull(pending.await());
    }

    @Test
    void explicitCountAndPercentageBothApplyToTheInitialCapacity() throws Exception {
        CfnResourceSignals.Pending pending = signals.begin("stack", "Compute", "AWS::AutoScaling::AutoScalingGroup",
                JSON.readTree("""
                        {"AutoScalingCreationPolicy":{},"ResourceSignal":{"Count":3,"Timeout":"PT1S"}}
                        """), JSON.readTree("{\"MinSize\":2}"));
        for (int index = 0; index < 3; index++) {
            signals.signal("stack", "Compute", "instance-" + index, "SUCCESS", events::add);
        }
        assertTrue(events.getLast().contains("3 of 3"));
        assertNull(pending.await());
    }

    @Test
    void stackCompletionRetiresOnlyItsOwnCollectors() throws Exception {
        begin("{\"ResourceSignal\":{}}");
        CfnResourceSignals.Pending other = signals.begin("other", "Compute", "AWS::EC2::Instance",
                JSON.readTree("{\"ResourceSignal\":{}}"), JSON.createObjectNode());
        signals.finishStack("stack");
        assertThrows(AwsException.class, () ->
                signals.signal("stack", "Compute", "first", "SUCCESS", events::add));
        signals.signal("other", "Compute", "second", "SUCCESS", events::add);
        assertNull(other.await());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[]", "{\"Other\":{}}", "{\"ResourceSignal\":null}",
            "{\"ResourceSignal\":{\"Count\":-1}}", "{\"ResourceSignal\":{\"Count\":1.5}}",
            "{\"ResourceSignal\":{\"Count\":true}}", "{\"ResourceSignal\":{\"Count\":\"2147483648\"}}",
            "{\"ResourceSignal\":{\"Timeout\":\"PT0S\"}}", "{\"ResourceSignal\":{\"Timeout\":\"P1D\"}}",
            "{\"ResourceSignal\":{\"Timeout\":\"PT12H1S\"}}", "{\"ResourceSignal\":{\"Timeout\":\"PT-1S\"}}",
            "{\"ResourceSignal\":{\"Extra\":true}}", "{\"AutoScalingCreationPolicy\":{}}"
    })
    void rejectsInvalidPoliciesBeforeRegisteringASignalCollector(String policy) throws Exception {
        assertThrows(AwsException.class, () -> begin(policy));
        assertThrows(AwsException.class, () ->
                signals.signal("stack", "Compute", "first", "SUCCESS", events::add));
    }

    @Test
    void aWaitConditionUsesTheRealCreationPolicySignalCollector() throws Exception {
        CfnResourceSignals.Pending collector = signals.begin("stack", "Wait", "AWS::CloudFormation::WaitCondition",
                JSON.readTree("{\"ResourceSignal\":{\"Count\":2,\"Timeout\":\"PT1S\"}}"), JSON.createObjectNode());

        signals.signal("stack", "Wait", "first", "SUCCESS", events::add);
        signals.signal("stack", "Wait", "second", "SUCCESS", events::add);

        assertNull(collector.await());
        assertEquals(2, events.size());
        signals.finish("stack", "Wait", collector);
        assertThrows(AwsException.class, () -> signals.signal("stack", "Wait", "late", "SUCCESS", events::add));
    }

    @Test
    void deletingTheParentStackCancelsANestedCreationPolicyWait() throws Exception {
        WaitConditionSignals waits = new WaitConditionSignals();
        waits.nestedStackStarted("child", "parent");
        CfnResourceSignals.Pending collector = signals.begin("child", "Wait", "AWS::CloudFormation::WaitCondition",
                JSON.readTree("{\"ResourceSignal\":{\"Timeout\":\"PT12H\"}}"), JSON.createObjectNode());
        CountDownLatch waiting = new CountDownLatch(1);
        FutureTask<String> outcome = new FutureTask<>(() -> waits.duringExternalWait("child", () -> {
            waiting.countDown();
            return collector.await();
        }, collector::cancel));
        Thread.startVirtualThread(outcome);
        assertTrue(waiting.await(5, TimeUnit.SECONDS));

        waits.cancel("parent");

        assertEquals("Resource creation cancelled", outcome.get(5, TimeUnit.SECONDS));
        waits.clearCancellation("parent");
        signals.finishStack("child");
        CfnResourceSignals.Pending next = signals.begin("child", "Next", "AWS::CloudFormation::WaitCondition",
                JSON.readTree("{\"ResourceSignal\":{}}"), JSON.createObjectNode());
        signals.signal("child", "Next", "ready", "SUCCESS", events::add);
        assertNull(waits.duringExternalWait("child", next::await, next::cancel));
    }

    @Test
    void unsupportedResourceTypesCannotSilentlyIgnoreTheirCreationPolicy() throws Exception {
        assertThrows(AwsException.class, () -> signals.begin("stack", "Bucket", "AWS::S3::Bucket",
                JSON.readTree("{\"ResourceSignal\":{}}"), JSON.createObjectNode()));
    }

    @Test
    void invalidSignalsCannotAffectTheCollector() throws Exception {
        CfnResourceSignals.Pending pending = begin("{\"ResourceSignal\":{}}");
        for (String id : List.of("", "x".repeat(65))) {
            assertThrows(AwsException.class, () ->
                    signals.signal("stack", "Compute", id, "SUCCESS", events::add));
        }
        assertThrows(AwsException.class, () ->
                signals.signal("stack", "Compute", "first", "UNKNOWN", events::add));
        assertThrows(AwsException.class, () ->
                signals.signal("stack", "Other", "first", "SUCCESS", events::add));
        signals.signal("stack", "Compute", "valid", "SUCCESS", events::add);
        assertNull(pending.await());
        assertEquals(1, events.size());
    }

    private CfnResourceSignals.Pending begin(String policy) throws Exception {
        return signals.begin("stack", "Compute", "AWS::EC2::Instance", JSON.readTree(policy), JSON.createObjectNode());
    }

    private CfnResourceSignals.Pending beginOnTimeline(String policy) throws Exception {
        return timed.begin("stack", "Compute", "AWS::EC2::Instance", JSON.readTree(policy), JSON.createObjectNode());
    }

    /** Starts {@code pending.await()} on its own thread and returns once its deadline is on the timeline. */
    private FutureTask<String> startWaiting(CfnResourceSignals.Pending pending) throws InterruptedException {
        FutureTask<String> outcome = new FutureTask<>(pending::await);
        Thread.ofVirtual().name("signal-wait").start(outcome);
        time.awaitWaiters(1);
        return outcome;
    }
}
