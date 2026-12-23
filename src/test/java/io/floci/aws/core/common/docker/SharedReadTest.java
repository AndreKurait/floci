package io.floci.aws.core.common.docker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
class SharedReadTest {

    // Catches: one read for each of a burst of callers, and a caller answered by a read that started before it asked,
    // which may have missed what it asks about.
    @Test
    void aBurstOfCallersSharesTheOneReadThatStartsAfterTheyAsked() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch firstMayEnd = new CountDownLatch(1);
        SharedRead shared = new SharedRead(() -> {
            if (reads.incrementAndGet() == 1) {
                firstStarted.countDown();
                awaitUninterrupted(firstMayEnd);
                return false;
            }
            return true;
        }, 0, System::nanoTime);
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            CompletableFuture<Boolean> first = CompletableFuture.supplyAsync(shared::fresh, threads);
            firstStarted.await();
            List<CompletableFuture<Boolean>> burst = new ArrayList<>();
            CountDownLatch asking = new CountDownLatch(200);
            for (int i = 0; i < 200; i++) {
                burst.add(CompletableFuture.supplyAsync(() -> {
                    asking.countDown();
                    return shared.fresh();
                }, threads));
            }
            asking.await();
            firstMayEnd.countDown();

            assertFalse(first.join());
            for (CompletableFuture<Boolean> caller : burst) {
                assertTrue(caller.join());
            }
        }
        // A caller that counted down but had not asked yet may need one more.
        assertTrue(reads.get() <= 3, "reads: " + reads.get());
    }

    @Test
    void theNextReadStartsAGapAfterTheOneBefore() {
        long gap = 40_000_000;
        List<Long> starts = new ArrayList<>();
        SharedRead shared = new SharedRead(() -> starts.add(System.nanoTime()), gap, System::nanoTime);

        for (int i = 0; i < 3; i++) {
            assertTrue(shared.fresh());
        }

        assertEquals(3, starts.size());
        for (int i = 1; i < 3; i++) {
            // The gap counts from just before the read, so a start seen within it can be a little less apart.
            assertTrue(starts.get(i) - starts.get(i - 1) > gap / 2, starts.toString());
        }
    }

    @Test
    void aReadThatFailsAnswersItsCallersAndTheNextIsMadeAfresh() {
        AtomicInteger reads = new AtomicInteger();
        SharedRead shared = new SharedRead(() -> {
            if (reads.incrementAndGet() == 1) {
                throw new IllegalStateException("not answering");
            }
            return true;
        }, 0, System::nanoTime);

        assertThrows(IllegalStateException.class, shared::fresh);
        assertTrue(shared.fresh());
        assertEquals(2, reads.get());
    }

    @Test
    void aCallerInterruptedWhileItWaitsIsToldNothing() {
        AtomicLong clock = new AtomicLong(1);
        AtomicInteger reads = new AtomicInteger();
        // The clock stands still, so the gap after the first read never ends.
        SharedRead shared = new SharedRead(() -> reads.incrementAndGet() > 0, 1_000_000_000L, clock::get);
        assertTrue(shared.fresh());
        clock.incrementAndGet();
        Thread.currentThread().interrupt();

        assertFalse(shared.fresh());
        assertTrue(Thread.interrupted());
        assertEquals(1, reads.get());
    }

    private static void awaitUninterrupted(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
