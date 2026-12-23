package io.floci.aws.core.common;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * How often a failure a client can cause at will is logged at warning: once per key in each {@link #WINDOW}. The
 * failures in between are logged at debug and counted into the next warning for the same key, so a client that keeps
 * reconnecting cannot flood the log, and no failure goes unaccounted for.
 *
 * @param <K> what tells one failure from another, such as a listener and its target; a record or a string
 */
public final class RepeatedWarnings<K> {

    public static final Duration WINDOW = Duration.ofSeconds(60);
    /** At most this many keys are tracked. A failure for a new key past it is logged at warning, untracked. */
    static final int MAX_KEYS = 4096;

    /** Whether to log one failure at warning, and how many failures of its key were logged at debug since the last. */
    public record Decision(boolean warn, int suppressed) {
        static final Decision DEBUG = new Decision(false, 0);

        /** What a warning ends with: how many like it were logged at debug since the previous one, or nothing. */
        public String more() {
            return suppressed == 0 ? "" : " (and " + suppressed + " more since the previous warning)";
        }
    }

    /** One key's current window: when its warning was logged, and the failures logged at debug since. */
    private record Window(long startNanos, int suppressed, Decision decision) {
    }

    private final LongSupplier nanoTime;
    private final long windowNanos = WINDOW.toNanos();
    private final Map<K, Window> windows = new ConcurrentHashMap<>();

    public RepeatedWarnings() {
        this(System::nanoTime);
    }

    /** As the default constructor, reading the time from {@code nanoTime}. */
    public RepeatedWarnings(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    /** Records one failure of {@code key}. */
    public Decision record(K key) {
        long now = nanoTime.getAsLong();
        if (windows.size() >= MAX_KEYS && !windows.containsKey(key)) {
            windows.values().removeIf(window -> expired(window, now));
            if (windows.size() >= MAX_KEYS) {
                return new Decision(true, 0);
            }
        }
        return windows.compute(key, (ignored, window) -> window == null || expired(window, now)
                ? new Window(now, 0, new Decision(true, window == null ? 0 : window.suppressed()))
                : new Window(window.startNanos(), window.suppressed() + 1, Decision.DEBUG)).decision();
    }

    private boolean expired(Window window, long now) {
        return now - window.startNanos() >= windowNanos;
    }
}
