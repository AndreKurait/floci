package io.floci.aws.services.cloudformation;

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
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The order, the concurrency and the end of one run over the resources a stack creates. */
@Timeout(30)
class ResourceCreationTest {
    private static final Executor WORKERS = task -> Thread.ofVirtual().start(task);
    private static final ResourceCreation.Room NO_BOUND = new ResourceCreation.Room(0);
    private final List<String> events = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger failures = new AtomicInteger();

    private ResourceCreation<String> creation(List<String> order, Map<String, Set<String>> dependencies, int limit) {
        return creation(order, dependencies, limit, NO_BOUND);
    }

    private ResourceCreation<String> creation(List<String> order, Map<String, Set<String>> dependencies, int limit,
                                              ResourceCreation.Room room) {
        return new ResourceCreation<>(order, dependencies, limit, room, () -> false, failures::incrementAndGet, WORKERS,
                Supplier::get);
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

    // Catches: two hundred stacks at once that each create twenty resources at a time and take longer than one by one.
    @ParameterizedTest
    @ValueSource(ints = {1, 8})
    void aStackCreatesOneAfterAnotherWhileOtherStacksFillTheRoom(int othersLimit) throws Exception {
        ResourceCreation.Room room = new ResourceCreation.Room(2);
        CountDownLatch othersCreate = new CountDownLatch(2);
        CountDownLatch othersEnd = new CountDownLatch(1);
        List<Thread> others = List.of(new Thread(() -> other(room, othersLimit, othersCreate, othersEnd)),
                new Thread(() -> other(room, othersLimit, othersCreate, othersEnd)));
        others.forEach(Thread::start);
        await(othersCreate);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        CountDownLatch together = new CountDownLatch(2);

        Map<String, Set<String>> dependencies = Map.of("c", Set.of("b"), "d", Set.of("c"), "e", Set.of("c"));
        creation(List.of("a", "b", "c", "d", "e"), dependencies, 8, room)
                .run(id -> {
                    int now = active.incrementAndGet();
                    if (id.equals("c")) {
                        othersEnd.countDown();
                        join(others);
                    } else if (Set.of("d", "e").contains(id)) {
                        together.countDown();
                        await(together);
                    } else {
                        peak.accumulateAndGet(now, Math::max);
                    }
                    active.decrementAndGet();
                    return null;
                });

        assertEquals(1, peak.get());
    }

    private void other(ResourceCreation.Room room, int limit, CountDownLatch creating, CountDownLatch end) {
        creation(List.of("other"), Map.of(), limit, room).run(id -> {
            creating.countDown();
            await(end);
            return null;
        });
    }

    private static void join(List<Thread> threads) {
        for (Thread thread : threads) {
            try {
                thread.join(10_000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        }
    }

    @Test
    void aLimitOfOneCreatesInOrderOnTheCallingThread() {
        Thread caller = Thread.currentThread();

        creation(List.of("a", "b", "c"), Map.of("b", Set.of("a")), 1).run(id -> {
            assertSame(caller, Thread.currentThread());
            events.add(id);
            return null;
        });

        assertEquals(List.of("a", "b", "c"), events);
    }

    @Test
    void afterAFailureNothingStartsAndWhatHasStartedEndsFirst() {
        CountDownLatch creating = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        ResourceCreation<String> creation = new ResourceCreation<>(List.of("slow", "bad", "afterSlow", "afterBad"),
                Map.of("afterSlow", Set.of("slow"), "afterBad", Set.of("bad")), 8, NO_BOUND, () -> false, () -> {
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

    @Test
    void aResourceWaitingForASignalLeavesRoomForTheOneThatSendsIt() {
        CountDownLatch signal = new CountDownLatch(1);

        assertEquals(List.of(), creation(List.of("wait1", "wait2", "signaller"), Map.of(), 2).run(id -> {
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
        ResourceCreation<String> creation = new ResourceCreation<>(List.of("a", "b", "c"),
                Map.of("c", Set.of("a", "b")), 8, NO_BOUND,
                () -> false, failures::incrementAndGet, WORKERS, work -> {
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
        ResourceCreation<String> creation = new ResourceCreation<>(List.of("a", "b"), Map.of(), 8, NO_BOUND, () -> false,
                failures::incrementAndGet, worker -> {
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
        ResourceCreation<String> creation = new ResourceCreation<>(List.of("a"), Map.of(), 8, NO_BOUND, () -> false, () -> {
            throw new IllegalStateException("no listener");
        }, WORKERS, Supplier::get);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> creation.run(id -> id + " failed"));

        assertEquals("no listener", thrown.getMessage());
    }

    @Test
    void aStoppedRunStartsNothingElse() {
        AtomicBoolean stop = new AtomicBoolean();
        ResourceCreation<String> creation = new ResourceCreation<>(List.of("a", "b"), Map.of("b", Set.of("a")), 8, NO_BOUND,
                stop::get, failures::incrementAndGet, WORKERS, Supplier::get);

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
        ResourceCreation<String> creation = new ResourceCreation<>(List.of("a", "b"), Map.of("b", Set.of("a")), 8, NO_BOUND,
                () -> false, failures::incrementAndGet, Runnable::run, Supplier::get);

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
