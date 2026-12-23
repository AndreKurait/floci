package io.floci.aws.lifecycle;

import org.jboss.logging.Logger;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/** Logs how long each phase of a shutdown took, naming its steps of a second or more, the slowest first. */
final class ShutdownTimes {

    private static final long NAMED_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final Logger log;
    private final LongSupplier nanoTime;
    private final Map<String, Long> steps = new ConcurrentHashMap<>();
    private String phase;
    private long phaseStarted;
    private long started;

    ShutdownTimes(Logger log, LongSupplier nanoTime) {
        this.log = log;
        this.nanoTime = nanoTime;
    }

    /** Ends the phase in progress with its line, and begins {@code next} unless that is the phase in progress. */
    void enter(String next) {
        if (next.equals(phase)) {
            return;
        }
        long now = nanoTime.getAsLong();
        if (phase == null) {
            started = now;
        } else {
            logPhase(now);
        }
        phase = next;
        phaseStarted = now;
    }

    /** Ends the last phase with its line, and logs the time since the first one began. */
    void end() {
        long now = nanoTime.getAsLong();
        logPhase(now);
        phase = null;
        log.infov("Shutdown took {0} s", seconds(now - started));
    }

    /** Runs a step of the phase in progress; steps may run side by side, and those of one name count together. */
    void run(String name, Runnable step) {
        long stepStarted = nanoTime.getAsLong();
        try {
            step.run();
        } finally {
            steps.merge(name, nanoTime.getAsLong() - stepStarted, Long::sum);
        }
    }

    private void logPhase(long now) {
        // A step that is the whole phase has nothing to add to it.
        steps.remove(phase);
        String slow = steps.entrySet().stream()
                .filter(step -> step.getValue() >= NAMED_NANOS)
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .map(step -> step.getKey() + " " + seconds(step.getValue()) + " s")
                .collect(Collectors.joining(", "));
        steps.clear();
        log.infov("Shutdown: {0} took {1} s{2}", phase, seconds(now - phaseStarted),
                slow.isEmpty() ? "" : " (" + slow + ")");
    }

    private static String seconds(long nanos) {
        return String.format(Locale.ROOT, "%.1f", nanos / 1e9);
    }
}
