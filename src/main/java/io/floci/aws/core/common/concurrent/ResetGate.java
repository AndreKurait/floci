package io.floci.aws.core.common.concurrent;

import io.floci.aws.core.common.AwsException;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Keeps a service's work on what it runs outside its storage, such as a container or a proxy, apart from an emulator
 * reset. The service does each piece of that work inside {@link #call}. A reset closes the gate, which refuses the
 * work that comes after it and waits a bounded time for the work inside, so that nothing is started once the reset
 * has read what there is to stop. It opens the gate again when it is over.
 */
public final class ResetGate {

    /** How long a reset waits for the work of one service before it fails, to be sent again. */
    public static final Duration WORK_WAIT = Duration.ofSeconds(15);

    private final String service;
    private final Duration workWait;
    /** How many pieces of work each account has inside. Its monitor guards {@link #closed} too. */
    private final Map<String, Integer> working = new HashMap<>();
    private final ThreadLocal<Integer> depth = ThreadLocal.withInitial(() -> 0);
    /** The accounts closed since the last reset, guarded as {@link #closed} is. */
    private final Set<String> closedAccounts = new HashSet<>();
    private boolean closed;

    /** @param service names the service in the refusals, as in "Redshift" */
    public ResetGate(String service) {
        this(service, WORK_WAIT);
    }

    public ResetGate(String service, Duration workWait) {
        this.service = service;
        this.workWait = workWait;
    }

    /**
     * Does {@code work} on a resource of the account, or refuses it with {@code ServiceUnavailable} (503) while the
     * gate is closed, and for good with {@code AccessDeniedException} (403) once the account is. What the work calls
     * in turn is part of it and goes on after the gate has closed.
     */
    public <T> T call(String accountId, Supplier<T> work) {
        try (Pass pass = enter(accountId)) {
            return pass.call(work);
        }
    }

    /**
     * Lets in work that another thread goes on with, or refuses it as {@link #call} does. It is inside from here on,
     * so a reset waits for it although that thread has not begun yet, until the pass is closed.
     */
    public Pass enter(String accountId) {
        synchronized (working) {
            if (closed && depth.get() == 0) {
                throw new AwsException("ServiceUnavailable", "Floci's state is being reset. Try again.", 503);
            }
            if (depth.get() == 0 && closedAccounts.contains(accountId)) {
                throw new AwsException("AccessDeniedException", "The account " + accountId + " is closed.", 403);
            }
            working.merge(accountId, 1, Integer::sum);
        }
        return new Pass(accountId);
    }

    /** One piece of work inside the gate, which ends when it is closed. */
    public final class Pass implements AutoCloseable {

        private final String accountId;
        private final AtomicBoolean ended = new AtomicBoolean();

        private Pass(String accountId) {
            this.accountId = accountId;
        }

        /** Does the work, or a part of it, on the calling thread. */
        public <T> T call(Supplier<T> work) {
            int outer = depth.get();
            depth.set(outer + 1);
            try {
                return work.get();
            } finally {
                if (outer == 0) {
                    depth.remove();
                } else {
                    depth.set(outer);
                }
            }
        }

        @Override
        public void close() {
            if (ended.compareAndSet(false, true)) {
                synchronized (working) {
                    working.computeIfPresent(accountId, (account, count) -> count == 1 ? null : count - 1);
                    working.notifyAll();
                }
            }
        }
    }

    /** Whether the account has work inside at this moment. */
    public boolean isWorking(String accountId) {
        synchronized (working) {
            return working.containsKey(accountId);
        }
    }

    /**
     * Refuses new work and waits for the work inside. Throws {@code ServiceUnavailable} (503) when that is not over in
     * time; the gate stays closed until {@link #open()} all the same, which a reset calls for a check that failed too.
     */
    public void close() {
        synchronized (working) {
            closed = true;
        }
        if (!awaitWork(accountId -> true)) {
            throw unfinished();
        }
    }

    /** What a reset is refused with while work of the service goes on. */
    public AwsException unfinished() {
        return new AwsException("ServiceUnavailable",
                "Work on " + service + " resources is still in progress. Retry the reset.", 503);
    }

    public void open() {
        synchronized (working) {
            closed = false;
        }
    }

    /**
     * Refuses the work of an account that is purged and waits for the work inside, which began before. Throws when
     * that is not over in time, so that the purge is tried again; the account stays closed all the same.
     */
    public void closeAccount(String accountId) {
        synchronized (working) {
            closedAccounts.add(accountId);
        }
        if (!awaitWork(accountId::equals)) {
            throw new IllegalStateException("Work on " + service + " resources of account " + accountId
                    + " is still in progress");
        }
    }

    /** Lets in the accounts that were closed: a reset forgets that they were. */
    public void openAccounts() {
        synchronized (working) {
            closedAccounts.clear();
        }
    }

    /**
     * Waits until no account that {@code ofAccount} accepts has work inside, and returns whether that was so in time.
     * The caller has seen to it first that no new work of such an account comes in.
     */
    public boolean awaitWork(Predicate<String> ofAccount) {
        long deadline = System.nanoTime() + workWait.toNanos();
        synchronized (working) {
            while (working.keySet().stream().anyMatch(ofAccount)) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    return false;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(working, left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return true;
    }
}
