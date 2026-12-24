package io.floci.aws.services.cloudformation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * One run over the resources a stack creates. As on AWS, each starts once every resource it depends on is created, so
 * resources independent of each other are created at the same time, here at most {@code limit} at once. Once one fails,
 * or {@code stop} says so, no other starts, and the run ends when those already started have.
 *
 * <p>A resource that only waits for a signal, a wait condition or one with a {@code CreationPolicy}, does not count
 * against the limit while it waits: what sends its signal may be a resource that has yet to start.
 *
 * <p>All runs share a {@link Room}. While it is full, a stack that creates a resource starts no other beside it.
 */
final class ResourceCreation<R> {

    /** The resources that all stacks create at the moment, without those that only wait for a signal. */
    static final class Room {
        private final int size;
        private final AtomicInteger taken = new AtomicInteger();

        /** @param size how many resources fill it; 0 is a room that is never full */
        Room(int size) {
            this.size = size;
        }

        private boolean full() {
            return size > 0 && taken.get() >= size;
        }
    }

    /** How soon a stack looks again whether there is room, as what another stack ends does not wake it. */
    private static final long ROOM_POLL_MILLIS = 50;

    /** The run whose resource the current thread creates. */
    private static final ThreadLocal<ResourceCreation<?>> CURRENT = new ThreadLocal<>();

    private final List<String> order;
    /** The resources not started yet, in creation order, each with the dependencies not created yet. */
    private final Map<String, Set<String>> waiting = new LinkedHashMap<>();
    private final int limit;
    private final Room room;
    private final BooleanSupplier stop;
    private final Runnable onFailure;
    private final Executor workers;
    private final Function<Supplier<R>, R> scope;
    private final List<R> failed = new ArrayList<>();
    /** The threads creating a resource, which an interrupt of the run's own thread reaches too. */
    private final Set<Thread> creating = new HashSet<>();
    private int started;
    private int active;
    private boolean stopped;
    private boolean interrupted;
    private volatile boolean anyFailed;
    private Throwable abort;

    /**
     * @param order the resources, dependencies first; of several that may start, the first here does
     * @param dependencies what each depends on; a dependency that is not in {@code order} is ignored
     * @param room what this run shares with those of other stacks
     * @param stop asked before each resource starts
     * @param onFailure run once, when the first resource fails, to end the waits of those still being created
     * @param workers runs each resource on a thread of its own; not used with a limit of 1, which creates one resource
     *                after another in {@code order} on the calling thread
     * @param scope what a worker creates its resource in; one that cannot be opened fails the run as the resource would
     */
    ResourceCreation(List<String> order, Map<String, Set<String>> dependencies, int limit, Room room,
                     BooleanSupplier stop, Runnable onFailure, Executor workers, Function<Supplier<R>, R> scope) {
        this.order = List.copyOf(order);
        this.limit = Math.max(1, limit);
        this.room = room;
        this.stop = stop;
        this.onFailure = onFailure;
        this.workers = workers;
        this.scope = scope;
        Set<String> created = new LinkedHashSet<>(this.order);
        for (String id : this.order) {
            Set<String> unmet = new LinkedHashSet<>(dependencies.getOrDefault(id, Set.of()));
            unmet.retainAll(created);
            unmet.remove(id);
            waiting.put(id, unmet);
        }
    }

    /**
     * Creates every resource through {@code create}, which answers what failed, or null for a created resource.
     *
     * @return what failed, in the order it did, the first the cause of the others that were cancelled
     * @throws RuntimeException what {@code create} threw, once every started resource has ended
     */
    List<R> run(Function<String, R> create) {
        if (limit == 1) {
            for (String id : order) {
                if (stop.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                    break;
                }
                waiting.remove(id);
                R failure;
                room.taken.incrementAndGet();
                try {
                    failure = create.apply(id);
                } finally {
                    room.taken.decrementAndGet();
                }
                if (failure != null) {
                    fail(failure);
                    break;
                }
            }
            return List.copyOf(failed);
        }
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
                        wait(needsRoom() ? ROOM_POLL_MILLIS : 0);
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

    /** Whether a resource has failed, so one still being created is cancelled. */
    boolean anyFailed() {
        return anyFailed;
    }

    /** Called on the thread that creates a resource, as it starts to wait for a signal only. */
    static void waitStarted() {
        ResourceCreation<?> current = CURRENT.get();
        if (current != null) {
            current.count(-1);
        }
    }

    /** Ends what {@link #waitStarted} began. The resource goes on at once, even while others fill the limit. */
    static void waitEnded() {
        ResourceCreation<?> current = CURRENT.get();
        if (current != null) {
            current.count(1);
        }
    }

    private synchronized void count(int change) {
        active += change;
        room.taken.addAndGet(change);
        notifyAll();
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

    /** Whether a resource could start if other stacks created fewer. Caller holds the monitor. */
    private boolean needsRoom() {
        return !stopped && active > 0 && active < limit && room.full()
                && waiting.values().stream().anyMatch(Set::isEmpty);
    }

    // Caller holds the monitor.
    private String nextToStart() {
        if (stopped || active >= limit || active > 0 && room.full()) {
            return null;
        }
        for (Map.Entry<String, Set<String>> candidate : waiting.entrySet()) {
            if (candidate.getValue().isEmpty()) {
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
        active++;
        room.taken.incrementAndGet();
        try {
            workers.execute(() -> {
                R failure = null;
                Throwable thrown = null;
                begun();
                CURRENT.set(this);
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
            active--;
            room.taken.decrementAndGet();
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
            first = failed.isEmpty();
            failed.add(failure);
            stopped = true;
            anyFailed = true;
        }
        if (first) {
            onFailure.run();
        }
    }
}
