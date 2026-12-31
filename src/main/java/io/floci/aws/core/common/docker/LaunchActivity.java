package io.floci.aws.core.common.docker;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The requests with which this process launches containers: to create one, to start it or start it again, to connect it to a network
 * ({@link LaunchTrackingDockerHttpClient}). A machine connects its containers to networks one after the other, so launches at the same
 * time hold each other up. Here one that nobody waits for lets the others go first, with each of its requests.
 */
public final class LaunchActivity {

    /** The launches through this process's Docker client. */
    public static final LaunchActivity PROCESS = new LaunchActivity();

    /** How many requests of launches in the background run at once. No more are ahead of one that somebody waits for. */
    private static final int BACKGROUND_REQUESTS = 2;
    /**
     * How long a request of a launch in the background waits for others. Not longer, as its launch can hold a lock that one of
     * them needs.
     */
    static final long BACKGROUND_WAIT_NANOS = TimeUnit.MILLISECONDS.toNanos(500);

    private final ThreadLocal<Boolean> inBackground = ThreadLocal.withInitial(() -> false);
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition oneEnded = lock.newCondition();
    private final LongSupplier nanoTime;
    private int underWay;
    private int underWayInBackground;
    private boolean anyEnded;
    private long lastEndedNanos;

    public LaunchActivity() {
        this(System::nanoTime);
    }

    /** @param nanoTime the clock that {@link #isQuietFor} goes by */
    public LaunchActivity(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    /** Runs {@code request}, a part of a launch. One of a launch in the background lets the others go first for a while. */
    public <T> T track(Supplier<T> request) {
        if (inBackground.get()) {
            return trackInBackground(request);
        }
        change(() -> underWay++);
        try {
            return request.get();
        } finally {
            change(() -> {
                underWay--;
                ended();
            });
        }
    }

    private <T> T trackInBackground(Supplier<T> request) {
        lock.lock();
        try {
            long remaining = BACKGROUND_WAIT_NANOS;
            while ((underWay > 0 || underWayInBackground >= BACKGROUND_REQUESTS) && remaining > 0) {
                remaining = oneEnded.awaitNanos(remaining);
            }
        } catch (InterruptedException e) {
            // The request itself fails, as any other of an interrupted thread does.
            Thread.currentThread().interrupt();
        } finally {
            underWayInBackground++;
            lock.unlock();
        }
        try {
            return request.get();
        } finally {
            change(() -> {
                underWayInBackground--;
                ended();
            });
        }
    }

    private void ended() {
        anyEnded = true;
        lastEndedNanos = nanoTime.getAsLong();
    }

    private void change(Runnable count) {
        lock.lock();
        try {
            count.run();
            oneEnded.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Whether a launch that somebody waits for asks Docker for something at the moment. */
    public boolean isUnderWay() {
        lock.lock();
        try {
            return underWay > 0;
        } finally {
            lock.unlock();
        }
    }

    /** Whether no launch at all, one in the background included, has asked Docker for something in the last {@code nanos}. */
    public boolean isQuietFor(long nanos) {
        lock.lock();
        try {
            return underWay == 0 && underWayInBackground == 0
                    && (!anyEnded || nanoTime.getAsLong() - lastEndedNanos >= nanos);
        } finally {
            lock.unlock();
        }
    }

    /** Runs {@code launch}, which launches containers that nobody waits for on this thread. */
    public void runInBackground(Runnable launch) {
        inBackground.set(true);
        try {
            launch.run();
        } finally {
            inBackground.remove();
        }
    }
}
