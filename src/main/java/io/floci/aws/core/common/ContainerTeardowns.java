package io.floci.aws.core.common;

import io.floci.aws.core.common.concurrent.DeadlineWaits;
import io.floci.core.docker.ContainerTeardown;
import jakarta.enterprise.inject.Instance;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Runs every {@link ContainerTeardown} implementation, tolerating a failure in one so it
 * doesn't block the others or whatever cleanup the caller runs next. {@code EmulatorLifecycle}
 * (on {@code ShutdownEvent}) and {@code EmulatorInfoController} (on {@code /state/reset}) each
 * independently ran this identical loop before this class existed.
 */
public final class ContainerTeardowns {

    /** How many resources {@link #stopEach} stops at once, so a large shutdown does not flood the Docker daemon. */
    static final int STOP_WIDTH = 8;
    /**
     * How many containers {@link #stopContainers} stops at once, over every service that stops side by side. It is more
     * than {@link #STOP_WIDTH}, as such a stop is mostly a wait for the container to exit.
     */
    public static final int CONTAINER_STOP_WIDTH = 32;

    /** The container stops of the steps {@link #runForShutdown} runs side by side, set on each step's thread. */
    private static final ThreadLocal<Semaphore> SHARED_CONTAINER_STOPS = new ThreadLocal<>();

    private ContainerTeardowns() {
    }

    public static void stopAll(Instance<ContainerTeardown> teardowns, Logger log) {
        stopPrepared(prepareAll(teardowns, log), log);
    }

    /** Calls {@link ContainerTeardown#beginShutdown()} on every teardown, tolerating a failure in one. */
    public static void beginShutdown(Instance<ContainerTeardown> teardowns, Logger log) {
        for (ContainerTeardown teardown : teardowns) {
            try {
                teardown.beginShutdown();
            } catch (Exception e) {
                log.warnv(e, "Marking the shutdown failed for {0}; its teardown may wait for uses still active",
                        teardown.getClass().getSimpleName());
            }
        }
    }

    public static List<ContainerTeardown> prepareAll(Instance<ContainerTeardown> teardowns, Logger log) {
        return prepareAll(teardowns, log, (name, step) -> step.run());
    }

    /** As {@link #prepareAll(Instance, Logger)}, each preparation run by {@code timed} under its teardown's name. */
    public static List<ContainerTeardown> prepareAll(Instance<ContainerTeardown> teardowns, Logger log,
                                                     BiConsumer<String, Runnable> timed) {
        List<ContainerTeardown> ordered = new ArrayList<>();
        for (ContainerTeardown teardown : teardowns) {
            ordered.add(teardown);
        }
        ordered.sort(Comparator.comparingInt(ContainerTeardown::teardownOrder));
        for (ContainerTeardown teardown : ordered) {
            try {
                timed.accept(name(teardown), teardown::beginTeardown);
            } catch (Exception e) {
                log.warnv(e, "Container teardown preparation failed for {0}; producers may still be active during best-effort cleanup",
                        teardown.getClass().getSimpleName());
            }
        }
        return List.copyOf(ordered);
    }

    public static void stopPrepared(List<ContainerTeardown> ordered, Logger log) {
        ordered.forEach(teardown -> stop(teardown, log));
    }

    /**
     * {@link #stopPrepared} for the process shutdown: the teardowns of one {@link ContainerTeardown#teardownOrder()}
     * do not depend on each other, so they run side by side, and the next order starts once all of them have ended.
     * Each is run by {@code timed} under its name.
     */
    public static void stopPreparedForShutdown(List<ContainerTeardown> ordered, Logger log,
                                               BiConsumer<String, Runnable> timed) {
        ordered.stream()
                .collect(Collectors.groupingBy(ContainerTeardown::teardownOrder, TreeMap::new, Collectors.toList()))
                .values()
                .forEach(teardowns -> runForShutdown(teardowns,
                        teardown -> timed.accept(name(teardown), () -> stop(teardown, log)),
                        "Could not run every container teardown"));
    }

    /** The teardown's class without what its generated proxy appends, as in {@code EcsService_ClientProxy}. */
    private static String name(ContainerTeardown teardown) {
        return teardown.getClass().getSimpleName().replaceFirst("_.*", "");
    }

    private static void stop(ContainerTeardown teardown, Logger log) {
        try {
            teardown.stopManagedContainers();
        } catch (Exception | Error e) {
            log.warnv("Container teardown failed for {0}: {1}",
                    teardown.getClass().getSimpleName(), e.getMessage());
        }
    }

    /**
     * Runs independent shutdown steps side by side, all of them at once: what they stop with {@link #stopContainers}
     * shares one bound. Each has a request scope, as the observer of the shutdown event that would otherwise run it
     * does, and failures are thrown together as by {@link #stopEach}.
     */
    public static <T> void runForShutdown(List<T> steps, Consumer<T> action, String failureMessage) {
        // Fair, so a service with a few containers does not wait for all of one with hundreds.
        Semaphore containerStops = new Semaphore(CONTAINER_STOP_WIDTH, true);
        stopEach(steps, step -> {
            SHARED_CONTAINER_STOPS.set(containerStops);
            try {
                RequestScopes.runInScope(() -> action.accept(step));
            } finally {
                SHARED_CONTAINER_STOPS.remove();
            }
        }, failureMessage, steps.size());
    }

    /**
     * {@link #stopEach} for a service's containers, each with its own grace period: at most
     * {@link #CONTAINER_STOP_WIDTH} at once, counted together with those of the other services when
     * {@link #runForShutdown} runs the caller.
     */
    public static <T> void stopContainers(List<T> containers, Consumer<T> stop, String failureMessage) {
        Semaphore shared = SHARED_CONTAINER_STOPS.get();
        if (shared == null) {
            stopEach(containers, stop, failureMessage, CONTAINER_STOP_WIDTH);
            return;
        }
        stopEach(containers, container -> {
            shared.acquireUninterruptibly();
            try {
                stop.accept(container);
            } finally {
                shared.release();
            }
        }, failureMessage, CONTAINER_STOP_WIDTH);
    }

    /**
     * Reset can clear storage only after each stop succeeds. Await every attempt and aggregate
     * failures so another reset can retry the handles that were not removed.
     */
    public static <T> void stopForReset(List<T> resources, Consumer<T> stop) {
        stopEach(resources, stop, "Could not stop all runtimes during state reset");
    }

    /**
     * Runs {@code stop} for every resource, at most {@link #STOP_WIDTH} at once, and returns once every attempt has
     * ended. A failure never keeps another resource from its attempt; they are thrown together at the end, as the
     * suppressed failures of one {@link IllegalStateException} with {@code failureMessage}.
     */
    public static <T> void stopEach(List<T> resources, Consumer<T> stop, String failureMessage) {
        stopEach(resources, stop, failureMessage, STOP_WIDTH);
    }

    private static <T> void stopEach(List<T> resources, Consumer<T> stop, String failureMessage, int width) {
        if (resources.isEmpty()) {
            return;
        }
        try (ExecutorService executor = Executors.newFixedThreadPool(Math.min(width, resources.size()),
                Thread.ofVirtual().name("bounded-teardown-", 0).factory())) {
            List<CompletableFuture<Void>> stops = resources.stream()
                    .map(resource -> CompletableFuture.runAsync(() -> stop.accept(resource), executor))
                    .toList();
            IllegalStateException failure = new IllegalStateException(failureMessage);
            for (CompletableFuture<Void> task : stops) {
                try {
                    task.join();
                } catch (CompletionException stopFailure) {
                    failure.addSuppressed(stopFailure.getCause());
                }
            }
            if (failure.getSuppressed().length != 0) {
                throw failure;
            }
        }
    }

    public static <T> void stopInParallel(List<T> resources, Consumer<T> stop, Logger log) {
        stopInParallel(resources, stop, log, DeadlineWaits.SYSTEM);
    }

    /** As {@link #stopInParallel(List, Consumer, Logger)}, with its fifteen seconds counted by {@code waits}. */
    public static <T> void stopInParallel(List<T> resources, Consumer<T> stop, Logger log, DeadlineWaits waits) {
        stopInParallel(resources, stop, log, waits.nanoTime() + TimeUnit.SECONDS.toNanos(15), waits);
    }

    public static <T> void stopInParallel(List<T> resources, Consumer<T> stop, Logger log,
                                         long deadlineNanos) {
        stopInParallel(resources, stop, log, deadlineNanos, DeadlineWaits.SYSTEM);
    }

    /**
     * @param deadlineNanos the shared deadline, as a reading of {@code waits.nanoTime()}
     * @param waits the time source the deadline is measured on and the bounded wait for the stops
     */
    public static <T> void stopInParallel(List<T> resources, Consumer<T> stop, Logger log,
                                         long deadlineNanos, DeadlineWaits waits) {
        if (resources.isEmpty()) {
            return;
        }
        long remaining = Math.max(0, deadlineNanos - waits.nanoTime());
        if (remaining == 0) {
            log.warnv("Container drain deadline expired with {0} resource(s) pending", resources.size());
            return;
        }
        // Every owned container must receive its stop within the same deadline. A fixed worker
        // queue lets slow Docker calls consume that budget before later containers can even stop.
        ExecutorService executor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("container-teardown-", 0).factory());
        try {
            List<Future<Void>> drains = new ArrayList<>(resources.size());
            try {
                for (T resource : resources) {
                    Callable<Void> drain = () -> {
                        stop.accept(resource);
                        return null;
                    };
                    drains.add(executor.submit(drain));
                }
                awaitUntil(drains, deadlineNanos, waits);
            } finally {
                // A stop still running at the deadline is interrupted; a finished one is unaffected.
                for (Future<Void> drain : drains) {
                    drain.cancel(true);
                }
            }
            for (Future<Void> task : drains) {
                if (task.isCancelled()) {
                    log.warn("Container drain did not finish before the shared deadline");
                } else {
                    try {
                        task.get();
                    } catch (ExecutionException failure) {
                        log.warnv(failure.getCause(), "Container drain failed");
                    }
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            log.warn("Container drain interrupted");
        } finally {
            executor.shutdownNow();
        }
    }

    /** Returns once every drain is done or the deadline has passed, whichever is first. */
    private static void awaitUntil(List<Future<Void>> drains, long deadlineNanos, DeadlineWaits waits)
            throws InterruptedException {
        for (Future<Void> drain : drains) {
            if (drain.isDone()) {
                continue;
            }
            try {
                waits.get(drain, Math.max(0, deadlineNanos - waits.nanoTime()));
            } catch (ExecutionException | CancellationException expected) {
                // Reported with the other outcomes once the wait is over.
            } catch (TimeoutException expired) {
                return;
            }
        }
    }
}
