package io.floci.aws.services.cloudformation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * One run over the resources a stack creates. As on AWS, each starts once every resource it depends on is created, so
 * resources independent of each other are created at the same time, here at most {@code limit} at once. Once one fails,
 * or {@code stop} says so, no other starts, and the run ends when those already started have. With
 * {@link #failingAlone}, a failure stops only what depends on the resource.
 *
 * <p>A resource that only waits for a signal, a wait condition or one with a {@code CreationPolicy}, does not count
 * against the limit while it waits: what sends its signal may be a resource that has yet to start. Nor does one that
 * waits for what starts by itself ({@link #whileOnlyWaiting}). Custom resources count on their own, as the function of
 * one may wait for a resource beside it. Two of one function never run at once, whatever the limit: a function that
 * makes what it does not find fails by chance when it runs twice.
 */
public final class ResourceCreation<R> {

    /** What the resource that the current thread creates counts as. */
    private static final ThreadLocal<ResourceCreation<?>.Kind> CURRENT = new ThreadLocal<>();

    /** Resources that count against the limit together. */
    private final class Kind {
        private int active;

        private void count(int change) {
            synchronized (ResourceCreation.this) {
                active += change;
                ResourceCreation.this.notifyAll();
            }
        }
    }

    /** The resources not started yet, in creation order, each with the dependencies not created yet. */
    private final Map<String, Set<String>> waiting = new LinkedHashMap<>();
    private final int limit;
    private final Function<String, String> function;
    /** The functions whose custom resource is being created. */
    private final Set<String> busy = new HashSet<>();
    private final Kind customs = new Kind();
    private final Kind others = new Kind();
    private final BooleanSupplier stop;
    private final Runnable onFailure;
    private final Executor workers;
    private final Function<Supplier<R>, R> scope;
    private final List<R> failed = new ArrayList<>();
    /** The threads creating a resource, which an interrupt of the run's own thread reaches too. */
    private final Set<Thread> creating = new HashSet<>();
    private int started;
    private boolean stopped;
    private boolean interrupted;
    private volatile boolean anyFailed;
    private boolean failingAlone;
    private Throwable abort;

    /**
     * @param order the resources, dependencies first; of several that may start, the first here does
     * @param dependencies what each depends on; a dependency that is not in {@code order} is ignored
     * @param limit how many custom resources, and how many others, are created at once
     * @param function names the function of a custom resource, and is null for another resource
     * @param stop asked before each resource starts
     * @param onFailure run once, when the first resource fails, to end the waits of those still being created
     * @param workers runs each resource on a thread of its own
     * @param scope what a worker creates its resource in; one that cannot be opened fails the run as the resource would
     */
    ResourceCreation(List<String> order, Map<String, Set<String>> dependencies, int limit,
                     Function<String, String> function, BooleanSupplier stop, Runnable onFailure, Executor workers,
                     Function<Supplier<R>, R> scope) {
        this.limit = Math.max(1, limit);
        this.function = function;
        this.stop = stop;
        this.onFailure = onFailure;
        this.workers = workers;
        this.scope = scope;
        Set<String> created = new LinkedHashSet<>(order);
        for (String id : created) {
            Set<String> unmet = new LinkedHashSet<>(dependencies.getOrDefault(id, Set.of()));
            unmet.retainAll(created);
            unmet.remove(id);
            waiting.put(id, unmet);
        }
    }

    /**
     * Has the run go on after a failure with what does not depend on the resource, where {@code alone}: with the
     * rollback disabled, "A failure in one path doesn't affect other provisioning paths"
     * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stack-failure-options.html).
     */
    ResourceCreation<R> failingAlone(boolean alone) {
        failingAlone = alone;
        return this;
    }

    /**
     * Creates every resource through {@code create}, which answers what failed, or null for a created resource.
     *
     * @return what failed, in the order it did, the first the cause of the others that were cancelled
     * @throws RuntimeException what {@code create} threw, once every started resource has ended
     */
    List<R> run(Function<String, R> create) {
        synchronized (this) {
            while (true) {
                // A resource that ends as the interrupt arrives can wake the wait below in its place, which leaves the
                // interrupt pending.
                if (Thread.interrupted()) {
                    shutDown();
                }
                String next = nextToStart();
                if (next != null) {
                    start(next, create);
                } else if (started == 0) {
                    break;
                } else {
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        shutDown();
                    }
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (abort instanceof RuntimeException failure) {
            throw failure;
        }
        if (abort instanceof Error failure) {
            throw failure;
        }
        return List.copyOf(failed);
    }

    /** Whether every resource was started; what failed is {@link #run}'s answer. */
    synchronized boolean startedEvery() {
        return waiting.isEmpty();
    }

    /** Whether a resource has failed and ended the run with that, so one still being created is cancelled. */
    boolean anyFailed() {
        return anyFailed;
    }

    /** Called on the thread that creates a resource, as it starts to wait for a signal only. */
    static void waitStarted() {
        ResourceCreation<?>.Kind current = CURRENT.get();
        if (current != null) {
            current.count(-1);
        }
    }

    /** Ends what {@link #waitStarted} began. The resource goes on at once, even while others fill the limit. */
    static void waitEnded() {
        ResourceCreation<?>.Kind current = CURRENT.get();
        if (current != null) {
            current.count(1);
        }
    }

    /** Runs the {@code wait} of a resource for something that starts by itself, and lets others start meanwhile. */
    public static void whileOnlyWaiting(Runnable wait) {
        waitStarted();
        try {
            wait.run();
        } finally {
            waitEnded();
        }
    }

    private Kind kindOf(String id) {
        return function.apply(id) == null ? others : customs;
    }

    // Caller holds the monitor.
    private boolean hasRoom(String id) {
        String called = function.apply(id);
        return called == null ? others.active < limit : customs.active < limit && !busy.contains(called);
    }

    /**
     * Ends the run when its operation is shut down: no other resource starts, and what has started still has to end
     * before its stack is read. Caller holds the monitor.
     */
    private void shutDown() {
        interrupted = true;
        stopped = true;
        creating.forEach(Thread::interrupt);
    }

    // Caller holds the monitor.
    private String nextToStart() {
        if (stopped) {
            return null;
        }
        for (Map.Entry<String, Set<String>> candidate : waiting.entrySet()) {
            if (candidate.getValue().isEmpty() && hasRoom(candidate.getKey())) {
                if (stop.getAsBoolean()) {
                    stopped = true;
                    return null;
                }
                String id = candidate.getKey();
                waiting.remove(id);
                return id;
            }
        }
        return null;
    }

    // Caller holds the monitor.
    private void start(String id, Function<String, R> create) {
        started++;
        Kind kind = kindOf(id);
        kind.active++;
        if (kind == customs) {
            busy.add(function.apply(id));
        }
        try {
            workers.execute(() -> {
                R failure = null;
                Throwable thrown = null;
                begun();
                CURRENT.set(kind);
                try {
                    failure = scope.apply(() -> create.apply(id));
                } catch (Throwable unexpected) {
                    thrown = unexpected;
                } finally {
                    CURRENT.remove();
                }
                ended(id, failure, thrown);
            });
        } catch (RuntimeException | Error noWorker) {
            // It must count as ended, or the run waits for it forever.
            ended(id, null, noWorker);
        }
    }

    private synchronized void begun() {
        creating.add(Thread.currentThread());
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void ended(String id, R failure, Throwable thrown) {
        if (failure != null) {
            try {
                fail(failure);
            } catch (RuntimeException | Error unexpected) {
                thrown = unexpected;
            }
        }
        synchronized (this) {
            creating.remove(Thread.currentThread());
            started--;
            kindOf(id).active--;
            busy.remove(function.apply(id));
            if (thrown != null) {
                stopped = true;
                if (abort == null) {
                    abort = thrown;
                } else if (abort != thrown) {
                    abort.addSuppressed(thrown);
                }
            } else if (failure == null) {
                waiting.values().forEach(unmet -> unmet.remove(id));
            }
            notifyAll();
        }
    }

    private void fail(R failure) {
        boolean first;
        synchronized (this) {
            failed.add(failure);
            if (failingAlone) {
                return;
            }
            first = !anyFailed;
            stopped = true;
            anyFailed = true;
        }
        if (first) {
            onFailure.run();
        }
    }
}
