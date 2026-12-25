package io.floci.aws.services.rds.container;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.TimedExec;
import io.floci.core.docker.ContainerExec;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/** Waits for successful IAM-role SQL against PostgreSQL's final TCP listener. */
final class PostgresIamReadiness {
    private static final long BUDGET_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final long EXEC_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    private PostgresIamReadiness() {
    }

    @FunctionalInterface
    interface Probe {
        ContainerExec.Result run(Duration timeout);

        /**
         * After {@link #run} timed out, waits at most {@code nanos} for the exec it left running to end, and
         * answers whether it has: finished, or gone with its container. The default cannot tell, so a
         * timed-out exec is never followed by another one.
         */
        default boolean awaitEnded(long nanos) throws InterruptedException {
            return false;
        }
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(long nanos) throws InterruptedException;
    }

    /** A probe over {@code docker exec} that can tell when the exec it left behind on a timeout has ended. */
    static final class ExecProbe implements Probe {
        private final BiFunction<Duration, Consumer<String>, ContainerExec.Result> exec;
        private final Predicate<String> running;
        private final LongSupplier clock;
        private final Sleeper sleeper;
        private String lastExecId;

        ExecProbe(BiFunction<Duration, Consumer<String>, ContainerExec.Result> exec, Predicate<String> running,
                  LongSupplier clock, Sleeper sleeper) {
            this.exec = exec;
            this.running = running;
            this.clock = clock;
            this.sleeper = sleeper;
        }

        @Override
        public ContainerExec.Result run(Duration timeout) {
            lastExecId = null;
            return exec.apply(timeout, id -> lastExecId = id);
        }

        @Override
        public boolean awaitEnded(long nanos) throws InterruptedException {
            if (lastExecId == null) {
                return false;
            }
            long end = clock.getAsLong() + nanos;
            while (running.test(lastExecId)) {
                long left = end - clock.getAsLong();
                if (left <= 0) {
                    return false;
                }
                sleeper.sleep(Math.min(POLL_NANOS, left));
            }
            return true;
        }
    }

    static void await(DockerClient docker, String containerName, String containerId, String[] command) {
        await(docker, containerName, containerId, command, List.of());
    }

    static void await(DockerClient docker, String containerName, String containerId, String[] command,
                      List<String> environment) {
        Sleeper sleeper = TimeUnit.NANOSECONDS::sleep;
        ExecProbe probe = new ExecProbe((timeout, created) -> {
            ByteArrayOutputStream stdout = new ByteArrayOutputStream();
            ByteArrayOutputStream stderr = new ByteArrayOutputStream();
            ContainerExec.Result result = TimedExec.run(docker, containerId, command, environment,
                    timeout, stdout, stderr, created);
            return new ContainerExec.Result(result.exitCode(), stdout.toString(StandardCharsets.UTF_8),
                    stderr.toString(StandardCharsets.UTF_8) + result.stderr(), result.timedOut());
        }, execId -> TimedExec.isRunning(docker, execId), System::nanoTime, sleeper);
        await(containerName, probe, System::nanoTime, sleeper);
    }

    /**
     * Runs the role SQL until it succeeds, within one budget. Never two at once: an exec that timed out is
     * retried only after it has ended, because the SQL is idempotent (a DO block that creates only missing
     * roles, plus one password fixed before this loop), but two running together could still race. An exec
     * that cannot be created, started or read fails at once: its SQL is in an unknown state, and it usually
     * means the container or Docker is gone, which waiting does not fix.
     */
    static void await(String containerName, Probe probe, LongSupplier clock, Sleeper sleeper) {
        long deadline = clock.getAsLong() + BUDGET_NANOS;
        String lastOutput = "(no output)";
        String lastTimeout = null;
        int execTimeouts = 0;
        while (true) {
            checkInterrupted(containerName);
            long remaining = deadline - clock.getAsLong();
            if (remaining <= 0) {
                throw failure(containerName, lastOutput, execTimeouts, lastTimeout, false);
            }
            ContainerExec.Result result;
            try {
                result = probe.run(Duration.ofNanos(Math.min(EXEC_NANOS, remaining)));
            } catch (RuntimeException error) {
                checkInterrupted(containerName);
                throw new IllegalStateException("Could not initialize PostgreSQL IAM role in " + containerName, error);
            }
            checkInterrupted(containerName);
            if (result.timedOut()) {
                // Usually a slow host, not hung SQL. Its partial output never replaces the last psql error.
                execTimeouts++;
                lastTimeout = result.summary();
                boolean ended;
                try {
                    ended = probe.awaitEnded(Math.max(0, deadline - clock.getAsLong()));
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted initializing PostgreSQL IAM role in " + containerName, error);
                } catch (RuntimeException error) {
                    throw new IllegalStateException("Could not tell whether the timed-out PostgreSQL IAM role SQL "
                            + "in " + containerName + " has ended", error);
                }
                if (!ended) {
                    throw failure(containerName, lastOutput, execTimeouts, lastTimeout, true);
                }
            } else if (result.exitCode() == 0) {
                // A completed success stands even when exec overhead ran past the deadline: the roles exist,
                // and failing the launch would discard a working instance.
                return;
            } else {
                // Covers a missing exit status (-1) too: the exec has ended, so it is retried like any failure.
                lastOutput = result.summary();
            }
            remaining = deadline - clock.getAsLong();
            if (remaining <= 0) {
                throw failure(containerName, lastOutput, execTimeouts, lastTimeout, false);
            }
            try {
                sleeper.sleep(Math.min(POLL_NANOS, remaining));
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted initializing PostgreSQL IAM role in " + containerName, error);
            }
        }
    }

    private static void checkInterrupted(String containerName) {
        if (Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("Interrupted initializing PostgreSQL IAM role in " + containerName);
        }
    }

    private static IllegalStateException failure(String containerName, String lastOutput, int execTimeouts,
                                                 String lastTimeout, boolean stillRunning) {
        // Exec timeouts point at a slow host rather than at PostgreSQL never becoming ready.
        String detail = execTimeouts == 0 ? lastOutput
                : execTimeouts + " exec(s) did not finish in time (" + lastTimeout + ")"
                + (stillRunning ? ", and the last one had not ended, so it was not retried" : "")
                + "; last output: " + lastOutput;
        return new IllegalStateException("Timed out initializing PostgreSQL IAM role in " + containerName + ": "
                + detail);
    }
}
