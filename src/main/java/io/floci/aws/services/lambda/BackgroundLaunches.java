package io.floci.aws.services.lambda;

import io.floci.aws.core.common.docker.LaunchActivity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * The launches of environments that nobody waits for, those of provisioned concurrency in the background. They begin in the
 * order in which they were asked for, each at a moment without a launch that somebody waits for, whichever service that is of
 * ({@link LaunchActivity}). Few of them run at once, so that they leave the machine to the others.
 *
 * <p>One thread looks after all that wait. When each launch waited on a monitor in a virtual thread of its own, every one of
 * them kept a processor, and with as many launches as processors no other virtual thread of Floci ran any more.
 */
@ApplicationScoped
public class BackgroundLaunches {

    private static final Logger LOG = Logger.getLogger(BackgroundLaunches.class);

    /** How long a launch waits for such a moment. */
    static final long MAX_WAIT_NANOS = TimeUnit.MINUTES.toNanos(2);
    private static final long LOOK_MILLIS = 20;

    /**
     * @param outdated whether nobody wants the launch any more
     * @param dropped  what is done instead of the launch then
     */
    private record Waiting(Runnable launch, BooleanSupplier outdated, Runnable dropped, long deadlineNanos) {}

    private final LaunchActivity activity;
    private final LongSupplier nanoTime;
    private final ReentrantLock lock = new ReentrantLock();
    private final Deque<Waiting> waiting = new ArrayDeque<>();
    private int places;
    private boolean lookedAfter;

    @Inject
    public BackgroundLaunches() {
        this(LaunchActivity.PROCESS, System::nanoTime, Math.max(4, Runtime.getRuntime().availableProcessors() / 8));
    }

    BackgroundLaunches(LaunchActivity activity, LongSupplier nanoTime, int atOnce) {
        this.activity = activity;
        this.nanoTime = nanoTime;
        this.places = atOnce;
    }

    /** Runs {@code launch} when its turn has come, or {@code dropped} when {@code outdated} says before that nobody wants it any more. */
    void submit(Runnable launch, BooleanSupplier outdated, Runnable dropped) {
        lock.lock();
        try {
            waiting.addLast(new Waiting(launch, outdated, dropped, nanoTime.getAsLong() + MAX_WAIT_NANOS));
            if (lookedAfter) {
                return;
            }
            lookedAfter = true;
        } finally {
            lock.unlock();
        }
        lookAfter("lambda-background-launches", this::look);
    }

    /** Has one thread of its own ask {@code look} again and again, for work that waits for its moment, until it says that none is left. */
    static void lookAfter(String threadName, BooleanSupplier look) {
        Thread.ofVirtual().name(threadName).start(() -> {
            try {
                while (look.getAsBoolean()) {
                    Thread.sleep(LOOK_MILLIS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /** Begins the launches whose turn has come and drops the outdated ones. False once none waits any more. */
    private boolean look() {
        for (Waiting launch : snapshot()) {
            // Asked without the lock, because the answer needs the one of the launch's owner.
            try {
                if (launch.outdated().getAsBoolean()) {
                    remove(launch);
                    launch.dropped().run();
                }
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not drop the launch of an environment that nobody waits for");
            }
        }
        while (true) {
            Waiting next;
            lock.lock();
            try {
                next = waiting.peekFirst();
                if (next == null) {
                    lookedAfter = false;
                    return false;
                }
                if (places == 0 || (activity.isUnderWay() && nanoTime.getAsLong() - next.deadlineNanos() < 0)) {
                    return true;
                }
                waiting.removeFirst();
                places--;
            } finally {
                lock.unlock();
            }
            Thread.ofVirtual().name("lambda-background-launch").start(() -> {
                try {
                    activity.runInBackground(next.launch());
                } catch (RuntimeException e) {
                    LOG.warnv(e, "The launch of an environment that nobody waits for failed");
                } finally {
                    freePlace();
                }
            });
        }
    }

    private List<Waiting> snapshot() {
        lock.lock();
        try {
            return List.copyOf(waiting);
        } finally {
            lock.unlock();
        }
    }

    private void remove(Waiting launch) {
        lock.lock();
        try {
            waiting.remove(launch);
        } finally {
            lock.unlock();
        }
    }

    private void freePlace() {
        lock.lock();
        try {
            places++;
        } finally {
            lock.unlock();
        }
    }
}
