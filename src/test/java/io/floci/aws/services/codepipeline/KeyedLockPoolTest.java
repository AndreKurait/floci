package io.floci.aws.services.codepipeline;

import io.floci.aws.testing.LockWaits;
import io.floci.aws.testing.ThreadStates;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KeyedLockPoolTest {

    @Test
    void serializesSameKeyAndReleasesTheEntry() throws Exception {
        KeyedLockPool locks = new KeyedLockPool();
        int waitingCallers = 19;
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        Runnable countActive = () -> {
            int current = active.incrementAndGet();
            maxActive.accumulateAndGet(current, Math::max);
            active.decrementAndGet();
        };
        List<Caller> callers = new ArrayList<>();
        ExecutorService executor = Executors.newFixedThreadPool(waitingCallers);
        try {
            locks.withLock("pipeline", () -> {
                Thread owner = Thread.currentThread();
                for (int i = 0; i < waitingCallers; i++) {
                    callers.add(startCaller(executor, locks, countActive));
                }
                for (Caller caller : callers) {
                    ThreadStates.awaitBlockedBehind(caller.thread()::get, owner, caller.task(), Duration.ofSeconds(5));
                }
            });

            for (Caller caller : callers) {
                caller.task().get(5, TimeUnit.SECONDS);
            }
            assertEquals(1, maxActive.get());
            assertEquals(0, locks.size());
        } finally {
            executor.shutdownNow();
        }
    }

    private static Caller startCaller(ExecutorService executor, KeyedLockPool locks, Runnable action) {
        AtomicReference<Thread> thread = new AtomicReference<>();
        Future<?> task = executor.submit(() -> {
            thread.set(Thread.currentThread());
            locks.withLock("pipeline", action);
        });
        return new Caller(thread, task);
    }

    private record Caller(AtomicReference<Thread> thread, Future<?> task) {}

    @Test
    void releasesEntriesWhenActionsFail() {
        KeyedLockPool locks = new KeyedLockPool();

        assertThrows(IllegalStateException.class, () -> locks.withLock("pipeline", () -> {
            throw new IllegalStateException("boom");
        }));

        assertEquals(0, locks.size());
    }

    @Test
    void releasesEntriesForDistinctKeys() {
        KeyedLockPool locks = new KeyedLockPool();

        for (int i = 0; i < 1_000; i++) {
            locks.withLock("pipeline-" + i, () -> {});
        }

        assertEquals(0, locks.size());
    }

    @Test
    void serializesTwentyCallersAfterAllContend() throws Exception {
        KeyedLockPool locks = new KeyedLockPool();
        CountDownLatch ready = new CountDownLatch(20);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        // The first caller to get the lock keeps it until every other caller is waiting for it.
        AtomicReference<Thread> holder = new AtomicReference<>();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Set<Thread> callers = ConcurrentHashMap.newKeySet();
        List<CompletableFuture<Void>> tasks = new ArrayList<>();
        ExecutorService executor = Executors.newFixedThreadPool(20);
        try {
            for (int i = 0; i < 20; i++) {
                tasks.add(CompletableFuture.runAsync(() -> {
                    callers.add(Thread.currentThread());
                    ready.countDown();
                    try {
                        assertTrue(start.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    locks.withLock("pipeline", () -> {
                        int current = active.incrementAndGet();
                        maxActive.accumulateAndGet(current, Math::max);
                        try {
                            if (holder.compareAndSet(null, Thread.currentThread())) {
                                held.countDown();
                                assertTrue(release.await(10, TimeUnit.SECONDS));
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        } finally {
                            active.decrementAndGet();
                        }
                    });
                }, executor));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertTrue(held.await(5, TimeUnit.SECONDS));
            for (Thread caller : callers) {
                if (caller != holder.get()) {
                    LockWaits.awaitBlockedBehind(caller, holder.get());
                }
            }
            assertEquals(20, callers.size());
            assertEquals(1, active.get(), "only the holder is inside while the other 19 wait for the key");
            release.countDown();
            CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
            assertEquals(1, maxActive.get());
            assertEquals(0, locks.size());
        } finally {
            start.countDown();
            release.countDown();
            executor.shutdownNow();
        }
    }
}
