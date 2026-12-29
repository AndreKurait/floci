package io.floci.aws.services.ec2;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Bounded Docker operations that must all finish before failure handling can quarantine helpers. */
public final class PolicyApplyBatch {
    /** Many, as an operation waits for Docker and the kernel far longer than it computes. */
    static final int DEFAULT_WORKERS = 64;

    private PolicyApplyBatch() {}

    public static void run(List<Runnable> operations) {
        run(operations, DEFAULT_WORKERS);
    }

    /** As {@link #run(List)} with at most {@code width} operations at once; below 1 means the default. */
    public static void run(List<Runnable> operations, int width) {
        run(operations, width, () -> false);
    }

    /** As {@link #run(List, int)}, but begins no further operation once {@code pause} is true and each worker ran one. */
    static void run(List<Runnable> operations, int width, BooleanSupplier pause) {
        int maxWorkers = width < 1 ? DEFAULT_WORKERS : width;
        AtomicInteger next = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Thread> workers = new ArrayList<>(Math.min(maxWorkers, operations.size()));
        try {
            for (int index = 0; index < Math.min(maxWorkers, operations.size()); index++) {
                Thread worker = Thread.ofVirtual().name("security-group-policy-apply").unstarted(() -> {
                    while (failure.get() == null) {
                        int item = next.getAndIncrement();
                        if (item >= operations.size()) {
                            return;
                        }
                        try {
                            operations.get(item).run();
                        } catch (Throwable error) {
                            failure.compareAndSet(null, error);
                        }
                        if (pause.getAsBoolean()) {
                            return;
                        }
                    }
                });
                workers.add(worker);
                worker.start();
            }
        } catch (Throwable error) {
            failure.compareAndSet(null, error);
        }
        boolean interrupted = false;
        for (Thread worker : workers) {
            boolean joined = false;
            while (!joined) {
                try {
                    worker.join();
                    joined = true;
                } catch (InterruptedException error) {
                    interrupted = true;
                    failure.compareAndSet(null, error);
                }
            }
        }
        // Joining a completed worker need not observe a pending caller interrupt.
        if (interrupted || Thread.currentThread().isInterrupted()) {
            Thread.currentThread().interrupt();
            failure.compareAndSet(null,
                    new InterruptedException("Interrupted while applying security-group policies"));
        }
        Throwable error = failure.get();
        if (error instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (error != null) {
            throw new IllegalStateException("Could not apply security-group policies", error);
        }
    }
}
