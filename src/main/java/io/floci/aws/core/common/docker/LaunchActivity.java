package io.floci.aws.core.common.docker;

import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Whether containers are being launched at the moment, whoever asked for them, so that a launch nobody waits for can
 * let the others go first. A launch shows in what it asks Docker for: to create a container, to start it, to connect it to a
 * network ({@link LaunchTrackingDockerHttpClient}).
 */
public final class LaunchActivity {

    /** The launches through this process's Docker client. */
    public static final LaunchActivity PROCESS = new LaunchActivity(System::nanoTime);

    private final ThreadLocal<Boolean> inBackground = ThreadLocal.withInitial(() -> false);
    private final LongSupplier nanoTime;
    private int underWay;
    private boolean anyEnded;
    private long lastEnded;

    public LaunchActivity(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    /** Runs {@code request}, a part of a launch. One of a launch in the background is no activity others wait for. */
    public <T> T track(Supplier<T> request) {
        if (inBackground.get()) {
            return request.get();
        }
        synchronized (this) {
            underWay++;
        }
        try {
            return request.get();
        } finally {
            synchronized (this) {
                underWay--;
                anyEnded = true;
                lastEnded = nanoTime.getAsLong();
            }
        }
    }

    /** Whether no launch has asked Docker for anything within the last {@code nanos}, and none does now. */
    public synchronized boolean quietFor(long nanos) {
        return underWay == 0 && (!anyEnded || nanoTime.getAsLong() - lastEnded >= nanos);
    }

    /** From now on, or no longer, this thread launches containers that nobody waits for. */
    public void setInBackground(boolean background) {
        if (background) {
            inBackground.set(true);
        } else {
            inBackground.remove();
        }
    }
}
