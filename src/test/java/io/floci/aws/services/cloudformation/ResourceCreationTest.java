package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.provisioners.LambdaAliasDeployment;
import io.floci.aws.services.cloudformation.provisioners.LambdaVersionAliasCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContexts;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.ProvisionedConcurrencyPool;
import io.floci.aws.services.lambda.model.LambdaAlias;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The order, the concurrency and the end of one run over the resources a stack creates. */
@Timeout(30)
class ResourceCreationTest {
    private static final Executor WORKERS = task -> Thread.ofVirtual().start(task);
    /** {@code customA1} and {@code customA2} are custom resources of one function, {@code customA}. */
    private static final Function<String, String> FUNCTION =
            id -> id.startsWith("custom") ? id.substring(0, "customA".length()) : null;
    private final List<String> events = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger failures = new AtomicInteger();

    private ResourceCreation<String> creation(List<String> order, Map<String, Set<String>> dependencies, int limit) {
        return new ResourceCreation<>(order, dependencies, limit, FUNCTION, () -> false, failures::incrementAndGet,
                WORKERS, Supplier::get);
    }

    @Test
    void independentResourcesAreCreatedTogetherAndADependentOnceAllItNeedsAre() {
        CountDownLatch together = new CountDownLatch(2);
        ResourceCreation<String> creation = creation(List.of("a", "b", "c", "d"),
                Map.of("c", Set.of("a", "b", "elsewhere"), "d", Set.of("c")), 8);

        assertEquals(List.of(), creation.run(id -> {
            events.add("start " + id);
            if (Set.of("a", "b").contains(id)) {
                together.countDown();
                await(together);
            }
            events.add("end " + id);
            return null;
        }));

        assertTrue(creation.startedEvery());
        assertEquals(List.of("start c", "end c", "start d", "end d"), events.subList(4, 8));
        assertEquals(0, failures.get());
    }

    @Test
    void noMoreThanTheLimitAreCreatedAtOnce() {
        List<String> order = List.of("a", "b", "c", "d", "e", "f", "g");
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        CountDownLatch full = new CountDownLatch(3);

        creation(order, Map.of(), 3).run(id -> {
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            full.countDown();
            await(full);
            active.decrementAndGet();
            return null;
        });

        assertEquals(3, peak.get());
    }

    @Test
    void aLimitOfOneCreatesOneAfterAnotherInOrder() {
        creation(List.of("a", "b", "c"), Map.of("b", Set.of("a")), 1).run(id -> {
            events.add("start " + id);
            sleep();
            events.add("end " + id);
            return null;
        });

        assertEquals(List.of("start a", "end a", "start b", "end b", "start c", "end c"), events);
    }

    @Test
    void aFailureOnItsOwnStopsOnlyWhatDependsOnIt() {
        ResourceCreation<String> creation = creation(List.of("bad", "afterBad", "good", "worse", "afterGood"),
                Map.of("afterBad", Set.of("bad"), "afterGood", Set.of("good")), 1).failingAlone(true);

        List<String> failed = creation.run(id -> {
            events.add(id);
            return id.startsWith("bad") || id.equals("worse") ? id + " failed" : null;
        });

        assertEquals(List.of("bad", "good", "worse", "afterGood"), events);
        assertEquals(List.of("bad failed", "worse failed"), failed);
        assertEquals(0, failures.get());
        assertFalse(creation.anyFailed());
    }

    @Test
    void afterAFailureNothingStartsAndWhatHasStartedEndsFirst() {
        CountDownLatch creating = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        ResourceCreation<String> creation = new ResourceCreation<>(List.of("slow", "bad", "afterSlow", "afterBad"),
                Map.of("afterSlow", Set.of("slow"), "afterBad", Set.of("bad")), 8, FUNCTION, () -> false, () -> {
                    failures.incrementAndGet();
                    cancelled.countDown();
                }, WORKERS, Supplier::get);

        List<String> failed = creation.run(id -> {
            if (id.equals("bad")) {
                await(creating);
                return "bad failed";
            }
            creating.countDown();
            await(cancelled);
            assertTrue(creation.anyFailed());
            return id + " cancelled";
        });

        assertEquals(List.of("bad failed", "slow cancelled"), failed);
        assertEquals(1, failures.get());
        assertFalse(creation.startedEvery());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void aResourceWaitingForASignalLeavesRoomForTheOneThatSendsIt(int limit) {
        CountDownLatch signal = new CountDownLatch(1);

        assertEquals(List.of(), creation(List.of("wait1", "wait2", "signaller"), Map.of(), limit).run(id -> {
            if (id.equals("signaller")) {
                signal.countDown();
                return null;
            }
            ResourceCreation.waitStarted();
            try {
                await(signal);
            } finally {
                ResourceCreation.waitEnded();
            }
            return null;
        }));
    }

    // Catches: aliases of one stack that start their environments one after the other.
    @Test
    void aliasesWaitForTheirProvisionedConcurrencyAtTheSameTime() {
        LambdaService lambda = mock(LambdaService.class);
        when(lambda.getAlias(any(), any(), any()))
                .thenThrow(new AwsException("ResourceNotFoundException", "Alias not found", 404));
        when(lambda.createAlias(any(), any(), any(), any(), any(), any())).thenReturn(new LambdaAlias());
        CountDownLatch bothAsked = new CountDownLatch(2);
        ProvisionedConcurrencyPool environments = mock(ProvisionedConcurrencyPool.class);
        when(environments.put(any(), any(), any(), anyInt(), any())).thenAnswer(put -> {
            bothAsked.countDown();
            return new ProvisionedConcurrencyPool.Status(1, 0, 0, "IN_PROGRESS", null, "2026-12-10T00:00:00Z");
        });
        when(environments.get(any(), any(), any(), any())).thenAnswer(get -> {
            await(bothAsked);
            return new ProvisionedConcurrencyPool.Status(1, 1, 1, "READY", null, "2026-12-10T00:00:00Z");
        });
        LambdaVersionAliasCfnProvisioner aliases = new LambdaVersionAliasCfnProvisioner(lambda,
                CfnResourceAccesses.uncheckedFunctions(lambda), environments, mock(LambdaAliasDeployment.class));

        assertEquals(List.of(), creation(List.of("live", "canary"), Map.of(), 1).run(id -> {
            aliases.provision(ProvisionContexts.resource("AWS::Lambda::Alias", id), ProvisionContexts.json("""
                    {"FunctionName": "orders", "FunctionVersion": "3", "Name": "%s",
                     "ProvisionedConcurrencyConfig": {"ProvisionedConcurrentExecutions": 1}}""".formatted(id)),
                    new ProvisionContext(ProvisionContexts.passthroughEngine(), "us-east-1", "000000000000", "shop"));
            return null;
        }));
    }

    // Catches: a function that runs for two custom resources at once and makes twice what neither has found.
    @ParameterizedTest
    @ValueSource(ints = {1, 8})
    void customResourcesOfOneFunctionGoOneAfterAnotherBesideTheOthers(int limit) {
        CountDownLatch other = new CountDownLatch(1);

        assertEquals(List.of(), creation(List.of("customA1", "customA2", "other"), Map.of(), limit).run(id -> {
            if (id.equals("other")) {
                other.countDown();
                return null;
            }
            events.add("start " + id);
            await(other);
            sleep();
            events.add("end " + id);
            return null;
        }));

        assertEquals(List.of("start customA1", "end customA1", "start customA2", "end customA2"), events);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void theLimitHoldsForCustomResourcesAndForTheOthers(int limit) {
        CountDownLatch full = new CountDownLatch(2 * limit);
        AtomicInteger customs = new AtomicInteger();
        AtomicInteger others = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();

        creation(List.of("customA1", "customB1", "customC1", "a", "b", "c"), Map.of(), limit).run(id -> {
            AtomicInteger active = FUNCTION.apply(id) == null ? others : customs;
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            full.countDown();
            await(full);
            active.decrementAndGet();
            return null;
        });

        assertEquals(limit, peak.get());
    }

    @Test
    void anUnexpectedErrorIsThrownOnceEveryStartedResourceHasEnded() {
        CountDownLatch creating = new CountDownLatch(1);
        AtomicBoolean ended = new AtomicBoolean();
        ResourceCreation<String> creation = creation(List.of("slow", "broken"), Map.of(), 8);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> creation.run(id -> {
            if (id.equals("broken")) {
                await(creating);
                throw new IllegalStateException("broken template");
            }
            creating.countDown();
            sleep();
            ended.set(true);
            return null;
        }));

        assertEquals("broken template", thrown.getMessage());
        assertTrue(ended.get());
        assertFalse(creation.anyFailed());
    }

    @Test
    void aScopeThatCannotBeOpenedEndsTheRun() {
        AtomicInteger opened = new AtomicInteger();
        ResourceCreation<String> creation = new ResourceCreation<>(List.of("a", "b", "c"), Map.of("c", Set.of("a", "b")), 8,
                FUNCTION, () -> false, failures::incrementAndGet, WORKERS, work -> {
                    if (opened.incrementAndGet() == 2) {
                        throw new IllegalStateException("no scope");
                    }
                    return work.get();
                });

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> creation.run(id -> {
            events.add(id);
            return null;
        }));

        assertEquals("no scope", thrown.getMessage());
        assertEquals(1, events.size(), "neither the resource without a scope nor the one that needs it: " + events);
    }

    @Test
    void aWorkerThatCannotStartEndsTheRunOnceTheOthersHaveEnded() {
        AtomicInteger workers = new AtomicInteger();
        ResourceCreation<String> creation = new ResourceCreation<>(List.of("a", "b"), Map.of(), 8, FUNCTION,
                () -> false, failures::incrementAndGet, worker -> {
                    if (workers.incrementAndGet() == 2) {
                        throw new RejectedExecutionException("no thread");
                    }
                    WORKERS.execute(worker);
                }, Supplier::get);

        RejectedExecutionException thrown = assertThrows(RejectedExecutionException.class, () -> creation.run(id -> {
            sleep();
            events.add(id);
            return null;
        }));

        assertEquals("no thread", thrown.getMessage());
        assertEquals(List.of("a"), events);
    }

    @Test
    void aFailureThatCannotBeToldEndsTheRunToo() {
        ResourceCreation<String> creation = new ResourceCreation<>(List.of("a"), Map.of(), 8, FUNCTION,
                () -> false, () -> {
                    throw new IllegalStateException("no listener");
                }, WORKERS, Supplier::get);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> creation.run(id -> id + " failed"));

        assertEquals("no listener", thrown.getMessage());
    }

    @Test
    void aStoppedRunStartsNothingElse() {
        AtomicBoolean stop = new AtomicBoolean();
        ResourceCreation<String> creation = new ResourceCreation<>(List.of("a", "b"), Map.of("b", Set.of("a")), 8,
                FUNCTION, stop::get, failures::incrementAndGet, WORKERS, Supplier::get);

        assertEquals(List.of(), creation.run(id -> {
            events.add(id);
            stop.set(true);
            return null;
        }));

        assertEquals(List.of("a"), events);
        assertFalse(creation.startedEvery());
        assertEquals(0, failures.get());
    }

    @Test
    void anInterruptReachesWhatIsBeingCreatedAndNothingElseStarts() throws InterruptedException {
        CountDownLatch creating = new CountDownLatch(2);
        ResourceCreation<String> creation = creation(List.of("a", "b", "c"), Map.of("c", Set.of("a")), 8);
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread operation = Thread.ofVirtual().start(() -> {
            creation.run(id -> {
                creating.countDown();
                try {
                    TimeUnit.HOURS.sleep(1);
                } catch (InterruptedException e) {
                    events.add(id + " interrupted");
                }
                return null;
            });
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        await(creating);

        operation.interrupt();
        operation.join();

        assertEquals(Set.of("a interrupted", "b interrupted"), Set.copyOf(events));
        assertTrue(interrupted.get());
        assertFalse(creation.startedEvery());
    }

    @Test
    void anInterruptThatArrivesAsAResourceEndsStartsNothingElse() {
        // On the run's own thread, the resource has ended before the run can wait and see the interrupt there.
        ResourceCreation<String> creation = new ResourceCreation<>(List.of("a", "b"), Map.of("b", Set.of("a")), 8,
                FUNCTION, () -> false, failures::incrementAndGet, Runnable::run, Supplier::get);

        assertEquals(List.of(), creation.run(id -> {
            events.add(id);
            Thread.currentThread().interrupt();
            return null;
        }));

        assertTrue(Thread.interrupted());
        assertEquals(List.of("a"), events);
        assertFalse(creation.startedEvery());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 8})
    void nothingStartsOnceTheThreadIsInterrupted(int limit) {
        ResourceCreation<String> creation = creation(List.of("a", "b"), Map.of(), limit);

        Thread.currentThread().interrupt();
        creation.run(id -> {
            events.add(id);
            return null;
        });

        assertTrue(Thread.interrupted());
        assertEquals(List.of(), List.copyOf(events));
        assertFalse(creation.startedEvery());
    }

    private static void sleep() {
        try {
            TimeUnit.MILLISECONDS.sleep(100);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
