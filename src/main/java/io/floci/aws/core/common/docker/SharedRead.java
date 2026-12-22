package io.floci.aws.core.common.docker;

import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * A read of Docker that every caller waiting for one shares: at most one is in flight, and each starts at least a gap
 * after the one before it started, so a flood of callers costs a few reads a second.
 */
final class SharedRead {

    private final BooleanSupplier read;
    private final long gapNanos;
    private final LongSupplier clock;
    private boolean reading;
    private long readingSince;
    /** When the last finished read started; {@code Long.MIN_VALUE} before the first. */
    private long lastReadSince = Long.MIN_VALUE;
    private boolean lastReadSucceeded;

    /** {@code read} does the read and tells whether it succeeded; {@code clock} is {@link System#nanoTime}'s. */
    SharedRead(BooleanSupplier read, long gapNanos, LongSupplier clock) {
        this.read = read;
        this.gapNanos = gapNanos;
        this.clock = clock;
    }

    /**
     * Returns once a read that started after this call has finished: whether it succeeded, false when waiting for it
     * was interrupted.
     */
    boolean fresh() {
        long since = clock.getAsLong();
        synchronized (this) {
            while (true) {
                if (lastReadSince != Long.MIN_VALUE && lastReadSince - since >= 0) {
                    return lastReadSucceeded;
                }
                long gap = lastReadSince == Long.MIN_VALUE ? 0 : lastReadSince + gapNanos - clock.getAsLong();
                if (!reading && gap <= 0) {
                    break;
                }
                try {
                    if (reading) {
                        wait();
                    } else {
                        wait(Math.max(1, TimeUnit.NANOSECONDS.toMillis(gap)));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            reading = true;
            readingSince = clock.getAsLong();
        }
        boolean succeeded = false;
        try {
            succeeded = read.getAsBoolean();
        } finally {
            synchronized (this) {
                reading = false;
                lastReadSince = readingSince;
                lastReadSucceeded = succeeded;
                notifyAll();
            }
        }
        return succeeded;
    }
}
