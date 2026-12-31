package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AccountPurgeable;
import io.floci.core.lifecycle.Resettable;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Deletes groups behind the requests that asked for it, each group once at a time and on a thread of its own, as a
 * deletion takes as long as the group's instances take to end. A reset and Floci's end stop every deletion before the
 * stores are cleared or closed, and the closing of an account stops its own before EC2 ends its instances. A group a
 * deletion was not done with stays stored as being deleted, and the reconciler's next sweep starts its deletion again.
 */
@ApplicationScoped
public class AutoScalingGroupDeletions implements Resettable, AccountPurgeable {
    private static final Logger LOG = Logger.getLogger(AutoScalingGroupDeletions.class);
    /** For a deletion to see that it is stopped. It changes nothing stored afterwards even if it takes longer. */
    private static final Duration STOP_WAIT = Duration.ofSeconds(10);

    /**
     * What a deletion may still do: it ends for good with the next stop, so a deletion that outlasts a reset stays
     * stopped when later ones are let in again.
     */
    final class Turn {
        private final String accountId;
        private final long generation;

        private Turn(String accountId, long generation) {
            this.accountId = accountId;
            this.generation = generation;
        }

        boolean isOpen() {
            return open && generation == stops && !closedAccounts.contains(accountId);
        }

        /** Runs {@code change}, which a stop then waits for. Fails once this deletion is stopped. */
        <T> T whileOpen(Supplier<T> change) {
            admission.readLock().lock();
            try {
                if (!isOpen()) {
                    throw stopped();
                }
                return change.get();
            } finally {
                admission.readLock().unlock();
            }
        }
    }

    private record Deletion(String accountId, CompletableFuture<Void> done, Thread thread) {
    }

    /** Guarded by itself, as are {@link #open} and {@link #closedAccounts} for {@link #start}. */
    private final Map<String, Deletion> running = new HashMap<>();
    /** Read by whoever changes something stored, written by who stops the deletions. */
    private final ReentrantReadWriteLock admission = new ReentrantReadWriteLock();
    private volatile boolean open = true;
    /** How often the deletions were stopped, written with {@link #admission} held. */
    private volatile long stops;
    /** Accounts that were closed, whose deletions end for good. Written with {@link #admission} held. */
    private final Set<String> closedAccounts = ConcurrentHashMap.newKeySet();
    /** Set for good at Floci's end. */
    private volatile boolean ending;
    private final Duration stopWait;

    public AutoScalingGroupDeletions() {
        this(STOP_WAIT);
    }

    AutoScalingGroupDeletions(Duration stopWait) {
        this.stopWait = stopWait;
    }

    /**
     * Starts the deletion of the account's group {@code group}, unless one is running, and answers with its end: normal
     * when the group is gone, else with what it failed for. At Floci's end it stays without an end, as the deletion
     * goes on after the next start: who waits for it is then found waiting, and not failed.
     */
    CompletableFuture<Void> start(String accountId, String group, Consumer<Turn> deletion) {
        String key = accountId + "::" + group;
        synchronized (running) {
            // Before the look at open: a stop in between then ends this deletion for good, too.
            long generation = stops;
            if (ending) {
                return new CompletableFuture<>();
            }
            if (!open || closedAccounts.contains(accountId)) {
                return CompletableFuture.failedFuture(stopped());
            }
            Deletion current = running.get(key);
            if (current != null) {
                return current.done();
            }
            CompletableFuture<Void> done = new CompletableFuture<>();
            Turn turn = new Turn(accountId, generation);
            Thread thread = Thread.ofVirtual().name("asg-deletion-" + key).unstarted(
                    () -> run(key, () -> deletion.accept(turn), done));
            running.put(key, new Deletion(accountId, done, thread));
            thread.start();
            return done;
        }
    }

    private void run(String key, Runnable deletion, CompletableFuture<Void> done) {
        Throwable failure = null;
        try {
            deletion.run();
        } catch (Throwable thrown) {
            failure = thrown;
        }
        // First, so that whoever sees the end and asks again starts another one.
        synchronized (running) {
            running.remove(key);
        }
        if (failure == null) {
            done.complete(null);
        } else if (!ending) {
            done.completeExceptionally(failure);
        }
    }

    private static IllegalStateException stopped() {
        return new IllegalStateException("The deletions of Auto Scaling groups are stopped");
    }

    void onStop(@Observes @Priority(1000) ShutdownEvent ignored) {
        // Before EC2 drains its workers and the stores are closed, as the reconciler.
        ending = true;
        stop();
    }

    @Override
    public void beforeReset() {
        stop();
    }

    @Override
    public void clear() {
        // Nothing is stored here.
    }

    @Override
    public void afterReset() {
        closedAccounts.clear();
        open = true;
    }

    /**
     * Before EC2 ends the account's instances, as {@link #purgeOrder} is. Fails when a deletion has not ended yet, so
     * that the purge is tried again before the account's records go.
     */
    @Override
    public void purgeAccount(String accountId) {
        admission.writeLock().lock();
        try {
            closedAccounts.add(accountId);
        } finally {
            admission.writeLock().unlock();
        }
        List<String> left = end(deletion -> accountId.equals(deletion.accountId()));
        if (!left.isEmpty()) {
            throw new IllegalStateException("Not ended yet: " + String.join(", ", left));
        }
    }

    void stop() {
        admission.writeLock().lock();
        try {
            open = false;
            stops++;
        } finally {
            admission.writeLock().unlock();
        }
        end(deletion -> true).forEach(left ->
                LOG.warnv("{0} has not ended yet and changes nothing stored from here on", left));
    }

    /** Interrupts the {@code chosen} deletions and names those that have not ended after the time for it. */
    private List<String> end(Predicate<Deletion> chosen) {
        List<Deletion> stopping;
        synchronized (running) {
            stopping = running.values().stream().filter(chosen).toList();
        }
        List<String> left = new ArrayList<>();
        stopping.forEach(deletion -> deletion.thread().interrupt());
        long deadline = System.nanoTime() + stopWait.toNanos();
        try {
            for (Deletion deletion : stopping) {
                Duration time = Duration.ofNanos(Math.max(1, deadline - System.nanoTime()));
                if (!deletion.thread().join(time)) {
                    left.add(deletion.thread().getName());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stopping.stream().map(Deletion::thread).filter(Thread::isAlive).map(Thread::getName)
                    .filter(name -> !left.contains(name)).forEach(left::add);
        }
        return left;
    }
}
