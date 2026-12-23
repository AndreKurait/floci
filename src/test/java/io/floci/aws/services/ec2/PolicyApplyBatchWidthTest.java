package io.floci.aws.services.ec2;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PolicyApplyBatchWidthTest {

    /** The most operations at once, when the first ones wait for each other until {@code expected} of them run. */
    private static int peakConcurrency(int operations, Integer width, int expected) {
        CountDownLatch together = new CountDownLatch(expected);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        List<Runnable> work = new ArrayList<>();
        for (int index = 0; index < operations; index++) {
            work.add(() -> {
                peak.accumulateAndGet(running.incrementAndGet(), Math::max);
                together.countDown();
                try {
                    together.await(10, TimeUnit.SECONDS);
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                running.decrementAndGet();
            });
        }
        if (width == null) {
            PolicyApplyBatch.run(work);
        } else {
            PolicyApplyBatch.run(work, width);
        }
        return peak.get();
    }

    @Test
    void aConfiguredWidthRunsThatManyOperationsAtOnce() {
        assertEquals(12, peakConcurrency(48, 12, 12));
    }

    @Test
    void theDefaultAndANonPositiveWidthRunSixtyFourAtOnce() {
        assertEquals(64, peakConcurrency(100, null, 64));
        assertEquals(64, peakConcurrency(100, 0, 64));
    }

    @Test
    void aWidthAboveTheOperationCountStartsOneWorkerPerOperation() {
        assertEquals(3, peakConcurrency(3, 16, 3));
    }
}
