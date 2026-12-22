package io.floci.aws.services.elbv2;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * How often a listener's failed target connection is logged at warning: once per listener, target and path in each
 * {@link #WINDOW}. The failures in between are logged at debug and counted into the next warning for the same key, so
 * a client that keeps reconnecting to a listener whose targets are down cannot flood the log, and no failure goes
 * unaccounted for.
 */
final class TargetConnectFailureLog {

    static final Duration WINDOW = Duration.ofSeconds(60);
    /** At most this many keys are tracked. A failure for a new key past it is logged at warning, untracked. */
    static final int MAX_KEYS = 4096;

    /** Whether to log one failure at warning, and how many failures of its key were logged at debug since the last. */
    record Decision(boolean warn, int suppressed) {
        static final Decision DEBUG = new Decision(false, 0);
    }

    private record Key(String listenerArn, String host, int port, String path) {
    }

    /** One key's current window: when its warning was logged, and the failures logged at debug since. */
    private record Window(long startNanos, int suppressed, Decision decision) {
    }

    private final LongSupplier nanoTime;
    private final long windowNanos = WINDOW.toNanos();
    private final Map<Key, Window> windows = new ConcurrentHashMap<>();

    TargetConnectFailureLog() {
        this(System::nanoTime);
    }

    TargetConnectFailureLog(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    /** Records one failed connection from {@code listenerArn} to {@code host}:{@code port} over {@code path}. */
    Decision record(String listenerArn, String host, int port, String path) {
        long now = nanoTime.getAsLong();
        Key key = new Key(listenerArn, host, port, path);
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
