package io.floci.aws.core.common;

import io.floci.aws.testing.ThreadStates;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class SweepWorkerTerminationTest {
    @Test
    void stopWaitsForTheWorkerToExitAfterTheExecutorTerminates() throws Exception {
        AtomicReference<SweepWorker> owner = new AtomicReference<>();
        CountDownLatch executorExited = new CountDownLatch(1);
        CountDownLatch releaseThread = new CountDownLatch(1);
        AtomicReference<Thread> workerThread = new AtomicReference<>();
        ThreadFactory factory = task -> {
            Thread thread = Thread.ofPlatform().daemon(true).unstarted(() -> {
                try {
                    task.run();
                } finally {
                    Thread.interrupted(); // shutdownNow may have interrupted this thread.
                    executorExited.countDown();
                    awaitRelease(releaseThread);
                }
            });
            workerThread.set(thread);
            return thread;
        };
        SweepWorker worker = new SweepWorker("sweep-tail", 3600, true, now -> owner.get().stop(),
                factory, Duration.ofSeconds(5));
        owner.set(worker);
        Thread caller = Thread.ofPlatform().unstarted(worker::stop);
        try {
            worker.start();
            assertTrue(executorExited.await(5, TimeUnit.SECONDS));
            caller.start();
            assertEquals(Thread.State.TIMED_WAITING, ThreadStates.awaitState(caller,
                    Set.of(Thread.State.TIMED_WAITING, Thread.State.TERMINATED), Duration.ofSeconds(5),
                    "caller joining the worker thread"));
            releaseThread.countDown();
            assertTrue(caller.join(Duration.ofSeconds(5)));
            assertFalse(workerThread.get().isAlive());
        } finally {
            releaseThread.countDown();
            worker.stop();
        }
    }

    @Test
    void stopReturnsWithinItsBudgetWhenTheSweepIgnoresInterruption() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> workerThread = new AtomicReference<>();
        SweepWorker worker = new SweepWorker("uncooperative-sweep", 3600, true, now -> {
            workerThread.set(Thread.currentThread());
            entered.countDown();
            awaitRelease(release);
        }, Thread.ofPlatform().daemon(true).factory(), Duration.ofMillis(25));
        try (ExecutorService caller = Executors.newSingleThreadExecutor()) {
            try {
                worker.start();
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                caller.submit(worker::stop).get(2, TimeUnit.SECONDS);
                assertTrue(workerThread.get().isAlive());
            } finally {
                release.countDown();
                worker.stop();
            }
        }
    }

    @Test
    void aSweepCanStopItsOwnWorker() throws Exception {
        AtomicReference<SweepWorker> owner = new AtomicReference<>();
        CountDownLatch stopped = new CountDownLatch(1);
        SweepWorker worker = new SweepWorker("self-stopping-sweep", true, 3600, true, now -> {
            owner.get().stop();
            stopped.countDown();
        });
        owner.set(worker);
        try {
            worker.start();
            assertTrue(stopped.await(3, TimeUnit.SECONDS));
        } finally {
            worker.stop();
        }
    }

    @Test
    void stopPreservesTheCallersInterruptFlag() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SweepWorker worker = new SweepWorker("interrupted-caller", true, 3600, true, now -> {
            entered.countDown();
            awaitRelease(release);
        });
        try {
            worker.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            Thread.currentThread().interrupt();
            worker.stop();
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
            release.countDown();
            worker.stop();
        }
    }

    @Test
    void stopWaitsForTheThreadAfterTheExecutorSignalsTermination() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch tailEntered = new CountDownLatch(1);
        CountDownLatch releaseTail = new CountDownLatch(1);
        AtomicReference<Thread> actual = new AtomicReference<>();
        AtomicReference<Throwable> tailFailure = new AtomicReference<>();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(() -> {
                try {
                    task.run();
                } finally {
                    Thread.interrupted();
                    tailEntered.countDown();
                    try {
                        if (!releaseTail.await(10, TimeUnit.SECONDS)) {
                            tailFailure.set(new AssertionError("Worker tail was not released"));
                        }
                    } catch (InterruptedException failure) {
                        tailFailure.set(failure);
                    }
                }
            }, "controlled-sweep-tail");
            actual.set(thread);
            return thread;
        });
        SweepWorker worker = new SweepWorker("controlled-sweep-tail", 3600, true, now -> {
            entered.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException expected) {
                interrupted.countDown();
            }
        }, scheduler, Clock.systemUTC());
        FutureTask<Void> stopped = new FutureTask<>(worker::stop, null);
        Thread caller = Thread.ofPlatform().name("sweep-stop-caller").unstarted(stopped);
        try {
            worker.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            caller.start();
            assertTrue(tailEntered.await(5, TimeUnit.SECONDS));
            assertEquals(0, interrupted.getCount());
            assertTrue(actual.get().isAlive());
            assertEquals(Thread.State.TIMED_WAITING, ThreadStates.awaitState(caller,
                    Set.of(Thread.State.TIMED_WAITING, Thread.State.TERMINATED), Duration.ofSeconds(5),
                    "caller joining the worker thread"));
            releaseTail.countDown();
            stopped.get(5, TimeUnit.SECONDS);
            assertFalse(actual.get().isAlive());
            assertNull(tailFailure.get());
        } finally {
            releaseTail.countDown();
            worker.stop();
            actual.get().join(5_000);
            assertFalse(actual.get().isAlive(), "The controlled worker must be cleaned up");
            assertTrue(caller.join(Duration.ofSeconds(5)), "The stop caller must be cleaned up");
        }
    }

    @Test
    void theSuppliedClockStillControlsScheduledSweeps() throws Exception {
        Instant fixed = Instant.parse("2030-01-07T02:00:00Z");
        AtomicReference<Instant> observed = new AtomicReference<>();
        CountDownLatch called = new CountDownLatch(1);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        SweepWorker worker = new SweepWorker("fixed-clock-sweep", 3600, true, now -> {
            observed.set(now);
            called.countDown();
        }, scheduler, Clock.fixed(fixed, ZoneOffset.UTC));
        try {
            worker.start();
            assertTrue(called.await(5, TimeUnit.SECONDS));
        } finally {
            worker.stop();
        }
        assertEquals(fixed, observed.get());
        assertTrue(scheduler.isTerminated());
    }

    private static void awaitRelease(CountDownLatch release) {
        while (release.getCount() > 0) {
            try {
                release.await();
            } catch (InterruptedException ignored) {
                // Only the test releases this worker, even after shutdown interrupts it.
            }
        }
    }
}
