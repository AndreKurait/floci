package io.floci.aws.services.rds.container;

import io.floci.aws.core.common.docker.ContainerExec;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class PostgresIamReadinessTest {
    private static final ContainerExec.Result READY = new ContainerExec.Result(0, "DO", "", false);
    private static final ContainerExec.Result STARTING =
            new ContainerExec.Result(2, "", "connection refused", false);
    private static final ContainerExec.Result TIMED_OUT =
            new ContainerExec.Result(-1, "", "Timed out after 5s", true);

    @Test
    void successfulSqlReturnsWithoutSleeping() {
        PostgresIamReadiness.await("postgres", timeout -> {
            assertTrue(timeout.compareTo(Duration.ofSeconds(5)) <= 0);
            return READY;
        }, () -> 0, nanos -> fail("A ready database must not sleep"));
    }

    @Test
    void catchesReadinessJustAfterAOneSecondBoundary() {
        AtomicLong now = new AtomicLong();
        long readyAt = TimeUnit.MILLISECONDS.toNanos(1050);
        PostgresIamReadiness.await("postgres", timeout -> now.get() >= readyAt ? READY : STARTING,
                now::get, now::addAndGet);
        assertTrue(now.get() >= readyAt);
        assertTrue(now.get() < TimeUnit.MILLISECONDS.toNanos(1200),
                "Readiness just after one second must not wait for the two-second boundary");
    }

    @Test
    void fastPollingPreservesTheFullReadinessBudget() {
        AtomicLong now = new AtomicLong();
        long readyAt = TimeUnit.MILLISECONDS.toNanos(59_800);
        PostgresIamReadiness.await("postgres", timeout -> now.get() >= readyAt ? READY : STARTING,
                now::get, now::addAndGet);
        assertTrue(now.get() >= readyAt);
        assertTrue(now.get() < TimeUnit.SECONDS.toNanos(60));
    }

    @Test
    void expiryKeepsDiagnosticsAndBoundsEveryProbeByRemainingTime() {
        AtomicLong now = new AtomicLong();
        List<Duration> budgets = new ArrayList<>();
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> PostgresIamReadiness.await("postgres", timeout -> {
                    budgets.add(timeout);
                    return STARTING;
                }, now::get, now::addAndGet));
        assertEquals(TimeUnit.SECONDS.toNanos(60), now.get());
        assertTrue(failure.getMessage().contains("postgres"));
        assertTrue(failure.getMessage().contains("connection refused"));
        assertTrue(budgets.stream().allMatch(timeout -> !timeout.isNegative()
                && !timeout.isZero() && timeout.compareTo(Duration.ofSeconds(5)) <= 0));
        assertTrue(budgets.getLast().compareTo(Duration.ofSeconds(1)) < 0);
    }

    @Test
    void brokenExecFailsFastWithoutAnotherAttempt() {
        AtomicInteger calls = new AtomicInteger();
        IllegalStateException broken = new IllegalStateException("connection reset");
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> PostgresIamReadiness.await("rds-instance", timeout -> {
                    calls.incrementAndGet();
                    throw broken;
                }, () -> 0, nanos -> fail("A broken exec must not be retried: its SQL state is unknown")));
        assertEquals(1, calls.get());
        assertEquals(broken, failure.getCause());
        assertTrue(failure.getMessage().contains("rds-instance"));
    }

    @Test
    void timedOutExecCannotOverlapAnotherSqlAttempt() {
        AtomicInteger calls = new AtomicInteger();
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> PostgresIamReadiness.await("postgres", timeout -> {
                    calls.incrementAndGet();
                    return new ContainerExec.Result(-1, "", "exec timed out", true);
                }, () -> 0, nanos -> fail("A timed-out exec must be cleaned up, not retried")));
        assertEquals(1, calls.get());
        assertTrue(failure.getMessage().contains("exec timed out"));
    }

    @Test
    void successCompletedAfterTheDeadlineStands() {
        AtomicLong now = new AtomicLong();
        AtomicInteger calls = new AtomicInteger();
        PostgresIamReadiness.await("postgres", timeout -> {
            calls.incrementAndGet();
            now.set(TimeUnit.SECONDS.toNanos(61));
            return READY;
        }, now::get, nanos -> fail("A completed success must not sleep"));
        assertEquals(1, calls.get());
    }

    @Test
    void failureAfterTheDeadlineIsReportedWithoutAnotherAttempt() {
        AtomicLong now = new AtomicLong();
        AtomicInteger calls = new AtomicInteger();
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> PostgresIamReadiness.await("postgres", timeout -> {
                    calls.incrementAndGet();
                    now.set(TimeUnit.SECONDS.toNanos(61));
                    return STARTING;
                }, now::get, nanos -> fail("The expired budget must not sleep")));
        assertEquals(1, calls.get());
        assertTrue(failure.getMessage().contains("connection refused"));
    }

    @Test
    void timedOutExecIsRetriedOnlyAfterItHasEnded() {
        AtomicLong now = new AtomicLong();
        List<String> order = new ArrayList<>();
        PostgresIamReadiness.Probe probe = new PostgresIamReadiness.Probe() {
            @Override
            public ContainerExec.Result run(Duration timeout) {
                order.add("run");
                if (order.size() == 1) {
                    now.addAndGet(timeout.toNanos());
                    return TIMED_OUT;
                }
                return READY;
            }

            @Override
            public boolean awaitEnded(long nanos) {
                order.add("ended?");
                assertTrue(nanos > 0 && nanos <= TimeUnit.SECONDS.toNanos(55));
                now.addAndGet(TimeUnit.SECONDS.toNanos(2));
                return true;
            }
        };
        PostgresIamReadiness.await("postgres", probe, now::get, now::addAndGet);
        assertEquals(List.of("run", "ended?", "run"), order);
    }

    @Test
    void timedOutExecThatHasNotEndedIsNeverOverlapped() {
        AtomicInteger runs = new AtomicInteger();
        PostgresIamReadiness.Probe probe = new PostgresIamReadiness.Probe() {
            @Override
            public ContainerExec.Result run(Duration timeout) {
                runs.incrementAndGet();
                return TIMED_OUT;
            }

            @Override
            public boolean awaitEnded(long nanos) {
                return false;
            }
        };
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> PostgresIamReadiness.await("rds-instance", probe, () -> 0,
                        nanos -> fail("An exec still running must not be followed by another")));
        assertEquals(1, runs.get());
        assertTrue(failure.getMessage().contains("1 exec(s) did not finish in time"), failure.getMessage());
        assertTrue(failure.getMessage().contains("had not ended, so it was not retried"), failure.getMessage());
    }

    @Test
    void exhaustedBudgetReportsExecTimeoutsAndKeepsTheLastPsqlError() {
        AtomicLong now = new AtomicLong();
        AtomicInteger calls = new AtomicInteger();
        PostgresIamReadiness.Probe probe = new PostgresIamReadiness.Probe() {
            @Override
            public ContainerExec.Result run(Duration timeout) {
                if (calls.getAndIncrement() == 0) {
                    return STARTING;
                }
                now.addAndGet(timeout.toNanos());
                return new ContainerExec.Result(-1, "partial", "exec timed out", true);
            }

            @Override
            public boolean awaitEnded(long nanos) {
                return true;
            }
        };
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> PostgresIamReadiness.await("rds-instance", probe, now::get, now::addAndGet));
        assertTrue(calls.get() > 2, "Ended timed-out execs must be retried until the budget runs out");
        assertTrue(failure.getMessage().contains("rds-instance"));
        assertTrue(failure.getMessage().contains((calls.get() - 1) + " exec(s) did not finish in time"),
                failure.getMessage());
        assertTrue(failure.getMessage().endsWith("last output: connection refused"),
                "A timed-out exec must not replace the last psql error: " + failure.getMessage());
    }

    @Test
    void anExecWhoseEndCannotBeDeterminedIsNotRetried() {
        AtomicInteger runs = new AtomicInteger();
        IllegalStateException inspect = new IllegalStateException("docker inspect failed");
        PostgresIamReadiness.Probe probe = new PostgresIamReadiness.Probe() {
            @Override
            public ContainerExec.Result run(Duration timeout) {
                runs.incrementAndGet();
                return TIMED_OUT;
            }

            @Override
            public boolean awaitEnded(long nanos) {
                throw inspect;
            }
        };
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> PostgresIamReadiness.await("postgres", probe, () -> 0, nanos -> fail("must not sleep")));
        assertEquals(1, runs.get());
        assertEquals(inspect, failure.getCause());
    }

    @Test
    void missingExitStatusIsRetriedLikeAnyFailure() {
        AtomicLong now = new AtomicLong();
        AtomicInteger calls = new AtomicInteger();
        PostgresIamReadiness.await("postgres", timeout -> calls.getAndIncrement() == 0
                ? new ContainerExec.Result(-1, "", "no exit status", false) : READY, now::get, now::addAndGet);
        assertEquals(2, calls.get());
    }

    @Test
    void execProbeWaitsForTheTimedOutExecToEnd() throws Exception {
        AtomicLong now = new AtomicLong();
        AtomicInteger inspections = new AtomicInteger();
        List<String> inspected = new ArrayList<>();
        PostgresIamReadiness.ExecProbe probe = new PostgresIamReadiness.ExecProbe((timeout, created) -> {
            created.accept("exec-7");
            return TIMED_OUT;
        }, execId -> {
            inspected.add(execId);
            return inspections.incrementAndGet() < 3;
        }, now::get, now::addAndGet);
        assertTrue(probe.run(Duration.ofSeconds(5)).timedOut());
        assertTrue(probe.awaitEnded(TimeUnit.SECONDS.toNanos(1)));
        assertEquals(List.of("exec-7", "exec-7", "exec-7"), inspected);
        assertEquals(TimeUnit.MILLISECONDS.toNanos(200), now.get());
    }

    @Test
    void execProbeGivesUpWhenTheExecOutlivesTheBudget() throws Exception {
        AtomicLong now = new AtomicLong();
        PostgresIamReadiness.ExecProbe probe = new PostgresIamReadiness.ExecProbe((timeout, created) -> {
            created.accept("exec-8");
            return TIMED_OUT;
        }, execId -> true, now::get, now::addAndGet);
        probe.run(Duration.ofSeconds(5));
        assertFalse(probe.awaitEnded(TimeUnit.MILLISECONDS.toNanos(250)));
        assertEquals(TimeUnit.MILLISECONDS.toNanos(250), now.get());
    }

    @Test
    void execProbeWithoutACreatedExecCannotClaimItEnded() throws Exception {
        PostgresIamReadiness.ExecProbe probe = new PostgresIamReadiness.ExecProbe((timeout, created) -> TIMED_OUT,
                execId -> fail("No exec id to inspect"), () -> 0, nanos -> fail("must not sleep"));
        probe.run(Duration.ofSeconds(5));
        assertFalse(probe.awaitEnded(TimeUnit.SECONDS.toNanos(1)));
    }

    @Test
    void interruptedSleepRestoresTheInterruptFlag() {
        assertFalse(Thread.currentThread().isInterrupted());
        try {
            assertThrows(IllegalStateException.class,
                    () -> PostgresIamReadiness.await("postgres", timeout -> STARTING, () -> 0, nanos -> {
                        throw new InterruptedException("cancelled");
                    }));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void preexistingInterruptPreventsSqlExecution() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(IllegalStateException.class,
                    () -> PostgresIamReadiness.await("postgres", timeout -> {
                        fail("Cancelled initialization must not execute SQL");
                        return READY;
                    }, () -> 0, nanos -> fail("Cancelled initialization must not sleep")));
        } finally {
            Thread.interrupted();
        }
    }
}
