package io.floci.aws.services.ec2.net;

import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Has network helpers made anew that Floci stopped because they took no rules. Each interface has a few attempts, with
 * pauses before them that grow, so one whose helper Floci has to stop again and again is not tried for ever. Its first
 * stop is a warning in the log, and the end of the attempts an error.
 */
public final class HelperReplacements {
    private static final Logger LOG = Logger.getLogger(HelperReplacements.class);

    private final List<Duration> pauses;
    private final Duration lasting;
    /** By interface. Guarded by this object's monitor, under which nothing else is called. */
    private final Map<String, Series> series = new HashMap<>();

    public HelperReplacements() {
        this(List.of(Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofMinutes(2), Duration.ofMinutes(10),
                Duration.ofMinutes(10)), Duration.ofMinutes(10));
    }

    /**
     * @param pauses one before each attempt
     * @param lasting how long a helper has to last until its interface has all attempts again
     */
    public HelperReplacements(List<Duration> pauses, Duration lasting) {
        this.pauses = List.copyOf(pauses);
        this.lasting = lasting;
    }

    /** Makes the helper of an interface anew. It is called without a monitor. */
    public interface Replacement {
        /** @return false if the interface needs none any more */
        boolean make();
    }

    private static final class Series {
        /** For the helper that was stopped last, until an attempt begins. */
        private Replacement wanted;
        private int attempts;
        private boolean running;
        private long ended;
    }

    /**
     * Called for a helper that Floci has just stopped. Returns at once.
     *
     * @param owner the interface and what it belongs to, as the log names them
     */
    public void stopped(String interfaceId, String owner, String helper, String reason, Replacement replacement) {
        boolean again;
        synchronized (this) {
            series.values().removeIf(one -> !one.running && System.nanoTime() - one.ended >= lasting.toNanos());
            again = series.containsKey(interfaceId);
            Series current = series.computeIfAbsent(interfaceId, ignored -> new Series());
            current.wanted = replacement;
            if (!current.running) {
                current.running = true;
                Thread.ofVirtual().name("network-helper-" + interfaceId)
                        .start(() -> replace(interfaceId, owner, current));
            }
        }
        LOG.logv(again ? Logger.Level.INFO : Logger.Level.WARN, "Stopped network helper {0} of {1}, which did not take"
                + " its rules: {2}. Floci makes a new one", helper, owner, reason);
    }

    private void replace(String interfaceId, String owner, Series current) {
        boolean made = false;
        while (true) {
            Duration pause;
            synchronized (this) {
                if (current.attempts == pauses.size()) {
                    series.remove(interfaceId);
                    break;
                }
                pause = pauses.get(current.attempts++);
            }
            try {
                Thread.sleep(pause);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            Replacement replacement;
            synchronized (this) {
                replacement = current.wanted;
                current.wanted = null;
            }
            boolean needed = true;
            RuntimeException failure = null;
            try {
                needed = replacement.make();
            } catch (RuntimeException e) {
                failure = e;
                LOG.infov("Could not make a new network helper for {0} yet: {1}", owner, e.getMessage());
            }
            synchronized (this) {
                // Another stop meanwhile, of the new helper too, has its own.
                if (current.wanted == null && failure == null) {
                    current.running = false;
                    current.ended = System.nanoTime();
                    if (!needed) {
                        series.remove(interfaceId);
                        return;
                    }
                    made = true;
                    break;
                }
                if (current.wanted == null) {
                    current.wanted = replacement;
                }
            }
        }
        if (made) {
            LOG.infov("Made a new network helper for {0}", owner);
        } else {
            LOG.errorv("No network helper for {0}: Floci has tried {1} times to make one that lasts, and tries no more",
                    owner, pauses.size());
        }
    }
}
