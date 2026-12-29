package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Instance;

import java.time.Duration;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * The ends of running guests: which watch speaks for a container's present run, whether its end is still to be handled,
 * and how often its guest was started again in quick succession.
 */
final class Ec2GuestExits {

    /** Starts in quick succession before a guest is given up. */
    static final int QUICK_RESTARTS = 5;
    /** The pause before the second quick start. It doubles with every further one. */
    static final Duration FIRST_PAUSE = Duration.ofSeconds(1);
    /** A guest that ran this long after its last restart was through is counted anew. */
    static final Duration STEADY = Duration.ofSeconds(10);
    /** How long the end of a watched container may stay unhandled. A watch that Docker cut off never reports it. */
    static final Duration UNHANDLED = Duration.ofSeconds(30);

    private final LongSupplier nanoTime;
    private final Map<String, Watch> watches = new ConcurrentHashMap<>();
    private final Map<String, Integer> restarts = new ConcurrentHashMap<>();

    Ec2GuestExits(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    /**
     * A new watch of the container, which replaces an earlier one. {@code started} is whether the container is known to
     * have started since: the end of one that is not known to is not its guest's doing.
     */
    Watch expect(String containerId, boolean started) {
        Watch watch = new Watch(started, nanoTime.getAsLong());
        watches.put(containerId, watch);
        return watch;
    }

    boolean isCurrent(String containerId, Watch watch) {
        return watches.get(containerId) == watch;
    }

    void handled(String containerId, Watch watch) {
        watches.remove(containerId, watch);
    }

    /** Whether the container, which does not run, ended a moment ago and its end is still to be handled. */
    boolean isUnhandled(String containerId) {
        Watch watch = watches.get(containerId);
        return watch != null && watch.seenEndedFor(nanoTime.getAsLong()) < UNHANDLED.toNanos();
    }

    /**
     * Counts a start of a guest that has ended.
     *
     * @return the milliseconds to wait before it, or empty to give the guest up
     */
    OptionalLong pauseBeforeRestart(String containerId, Watch watch) {
        boolean steady = watch.started && nanoTime.getAsLong() - watch.since >= STEADY.toNanos();
        int count = restarts.compute(containerId, (id, before) -> steady || before == null ? 1 : before + 1);
        if (count > QUICK_RESTARTS) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(count == 1 ? 0 : FIRST_PAUSE.toMillis() << (count - 2));
    }

    /** The instance was started, given up or terminated: its guest's next restart is the first. */
    void forgetRestarts(Instance instance) {
        String containerId = instance.getDockerContainerId();
        if (containerId != null) {
            restarts.remove(containerId);
        }
    }

    static final class Watch {
        private final boolean started;
        private final long since;
        private Long seenEnded;

        private Watch(boolean started, long since) {
            this.started = started;
            this.since = since;
        }

        boolean started() {
            return started;
        }

        private synchronized long seenEndedFor(long now) {
            if (seenEnded == null) {
                seenEnded = now;
            }
            return now - seenEnded;
        }
    }
}
