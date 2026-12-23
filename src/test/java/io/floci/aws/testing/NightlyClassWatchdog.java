package io.floci.aws.testing;

import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Ends a nightly run's JVM when one test class runs past a limit, and names that class. A hung class used to hold
 * its whole job until the job's timeout cancelled it, and a cancelled job uploads nothing: the finished classes'
 * reports were lost with it, and the log blob too. This halts the JVM instead, so the job fails with the hung class
 * named, the thread dump saved and every finished class's report kept.
 *
 * <p>It is on only when {@code -Dnightly.class.timeout.minutes} is above zero, which the nightly workflow sets for
 * the container end-to-end groups. JUnit's own {@code @Timeout} cannot do this work: it interrupts one thread, and
 * never covers a Quarkus application's start or stop or a call that ignores interrupts.
 *
 * <p>Two things trip it: a class running longer than the limit, and no event at all, with no class running, for
 * longer than the limit before the run finishes (a hung close after the last class). The report,
 * {@value #REPORT_NAME} in surefire's report directory, starts with a {@code class=} line that
 * {@code .github/ci/run-nightly-checks.sh} reads to run the classes that did not get to run.
 */
public final class NightlyClassWatchdog implements TestExecutionListener {

    static final String LIMIT_PROPERTY = "nightly.class.timeout.minutes";
    static final String REPORT_NAME = "nightly-hung-class.txt";
    static final String NO_CLASS = "none";

    private static final Duration POLL = Duration.ofSeconds(30);
    private static final int HALT_STATUS = 98;

    record Hang(String className, String reason, Duration elapsed) {}

    private record Running(String className, long startedNanos) { }

    private final Duration limit;
    private final Duration poll;
    private final LongSupplier nanoClock;
    private final Consumer<Hang> onHang;
    private final Map<String, Running> running = new ConcurrentHashMap<>();
    private final AtomicBoolean tripped = new AtomicBoolean();
    private volatile boolean planRunning;
    private volatile long lastEventNanos;
    private volatile String lastFinishedClass = NO_CLASS;
    private ScheduledExecutorService scheduler;

    /** Loaded by JUnit's service loader; inert unless the limit property is set above zero. */
    public NightlyClassWatchdog() {
        this(limitFrom(System.getProperty(LIMIT_PROPERTY)), POLL, System::nanoTime,
                NightlyClassWatchdog::reportAndHalt);
    }

    NightlyClassWatchdog(Duration limit, Duration poll, LongSupplier nanoClock, Consumer<Hang> onHang) {
        this.limit = limit;
        this.poll = poll;
        this.nanoClock = nanoClock;
        this.onHang = onHang;
    }

    static Duration limitFrom(String minutes) {
        if (minutes == null || minutes.isBlank()) {
            return Duration.ZERO;
        }
        try {
            return Duration.ofMinutes(Math.max(0, Long.parseLong(minutes.trim())));
        } catch (NumberFormatException e) {
            System.err.println("NightlyClassWatchdog: ignoring " + LIMIT_PROPERTY + "=" + minutes
                    + ", which is not a number of minutes");
            return Duration.ZERO;
        }
    }

    @Override
    public void testPlanExecutionStarted(TestPlan testPlan) {
        if (limit.isZero()) {
            return;
        }
        lastEventNanos = nanoClock.getAsLong();
        planRunning = true;
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "nightly-class-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(this::check, poll.toMillis(), poll.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public void testPlanExecutionFinished(TestPlan testPlan) {
        planRunning = false;
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    @Override
    public void executionStarted(TestIdentifier identifier) {
        if (!planRunning) {
            return;
        }
        long now = nanoClock.getAsLong();
        lastEventNanos = now;
        classNameOf(identifier).ifPresent(name -> running.put(identifier.getUniqueId(), new Running(name, now)));
    }

    @Override
    public void executionFinished(TestIdentifier identifier, TestExecutionResult result) {
        if (!planRunning) {
            return;
        }
        lastEventNanos = nanoClock.getAsLong();
        Running finished = running.remove(identifier.getUniqueId());
        if (finished != null) {
            lastFinishedClass = finished.className();
        }
    }

    void check() {
        if (!planRunning) {
            return;
        }
        long now = nanoClock.getAsLong();
        Optional<Running> oldest = running.values().stream().min(Comparator.comparingLong(Running::startedNanos));
        if (oldest.isPresent()) {
            Duration elapsed = Duration.ofNanos(now - oldest.get().startedNanos());
            if (elapsed.compareTo(limit) > 0) {
                trip(new Hang(oldest.get().className(),
                        "the class has run for " + elapsed.toMinutes() + " minutes, past the limit of "
                                + limit.toMinutes(), elapsed));
            }
            return;
        }
        Duration idle = Duration.ofNanos(now - lastEventNanos);
        if (idle.compareTo(limit) > 0) {
            trip(new Hang(NO_CLASS,
                    "no class ran and no test reported for " + idle.toMinutes() + " minutes, past the limit of "
                            + limit.toMinutes() + ", after " + lastFinishedClass + " finished", idle));
        }
    }

    private void trip(Hang hang) {
        if (tripped.compareAndSet(false, true)) {
            onHang.accept(hang);
        }
    }

    private static Optional<String> classNameOf(TestIdentifier identifier) {
        if (!identifier.isContainer()) {
            return Optional.empty();
        }
        return identifier.getSource()
                .filter(ClassSource.class::isInstance)
                .map(source -> ((ClassSource) source).getClassName());
    }

    private static void reportAndHalt(Hang hang) {
        String dump = threadDump();
        System.err.println("Nightly check hung: " + hang.className() + ": " + hang.reason());
        System.err.println(dump);
        Path reportDir = Path.of(System.getProperty("basedir", "."), "target", "surefire-reports");
        try {
            System.err.println("Wrote " + writeReport(reportDir, hang, dump));
        } catch (IOException e) {
            System.err.println("NightlyClassWatchdog: could not write the report: " + e);
        }
        System.err.flush();
        System.out.flush();
        Runtime.getRuntime().halt(HALT_STATUS);
    }

    static Path writeReport(Path reportDir, Hang hang, String threadDump) throws IOException {
        Files.createDirectories(reportDir);
        String text = "class=" + hang.className() + "\n"
                + "reason=" + hang.reason() + "\n\n"
                + threadDump;
        return Files.writeString(reportDir.resolve(REPORT_NAME), text, StandardCharsets.UTF_8);
    }

    static String threadDump() {
        StringBuilder dump = new StringBuilder("Thread dump:\n");
        Thread.getAllStackTraces().entrySet().stream()
                .sorted(Comparator.comparing(entry -> entry.getKey().getName()))
                .forEach(entry -> {
                    Thread thread = entry.getKey();
                    dump.append('"').append(thread.getName()).append("\" daemon=").append(thread.isDaemon())
                            .append(" state=").append(thread.getState()).append('\n');
                    for (StackTraceElement frame : entry.getValue()) {
                        dump.append("\tat ").append(frame).append('\n');
                    }
                    dump.append('\n');
                });
        return dump.toString();
    }
}
