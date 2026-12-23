package io.floci.aws.services.lambda;

import io.floci.aws.core.common.concurrent.DeadlineWaits;
import io.floci.aws.core.common.docker.LaunchActivity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * The launches of environments that nobody waits for, those of provisioned concurrency in the background. Each lets every
 * launch that somebody waits for go first, whichever service it is of. They begin in the order in which they were asked for,
 * and few of them run at once, so that they leave the machine to the others.
 */
@ApplicationScoped
public class BackgroundLaunches {

    /** How long Docker has to be left alone before a launch in the background begins. */
    static final long QUIET_NANOS = TimeUnit.SECONDS.toNanos(2);
    /** How long a launch lets others go first. */
    static final long MAX_WAIT_NANOS = TimeUnit.MINUTES.toNanos(2);
    private static final long LOOK_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    private final LaunchActivity activity;
    private final DeadlineWaits waits;
    private final Deque<Object> waiting = new ArrayDeque<>();
    private int places;

    @Inject
    public BackgroundLaunches() {
        this(LaunchActivity.PROCESS, DeadlineWaits.SYSTEM, Math.max(4, Runtime.getRuntime().availableProcessors() / 8));
    }

    BackgroundLaunches(LaunchActivity activity, DeadlineWaits waits, int atOnce) {
        this.activity = activity;
        this.waits = waits;
        this.places = atOnce;
    }

    /** The time a launch may run in: what its thread asks Docker for until this is closed holds up no other launch. */
    final class Turn implements AutoCloseable {

        private Turn() {
            activity.setInBackground(true);
        }

        @Override
        public void close() {
            activity.setInBackground(false);
            synchronized (BackgroundLaunches.this) {
                places++;
                BackgroundLaunches.this.notifyAll();
            }
        }
    }

    /** Waits for the turn of a launch. Null when {@code outdated} says meanwhile that nobody wants it any more. */
    Turn await(BooleanSupplier outdated) throws InterruptedException {
        long deadline = waits.nanoTime() + MAX_WAIT_NANOS;
        Object launch = new Object();
        synchronized (this) {
            waiting.addLast(launch);
        }
        try {
            while (!outdated.getAsBoolean()) {
                synchronized (this) {
                    if (places > 0 && waiting.peekFirst() == launch
                            && (activity.quietFor(QUIET_NANOS) || waits.nanoTime() - deadline >= 0)) {
                        places--;
                        return new Turn();
                    }
                    waits.waitOn(this, LOOK_NANOS);
                }
            }
            return null;
        } finally {
            synchronized (this) {
                waiting.remove(launch);
                notifyAll();
            }
        }
    }
}
