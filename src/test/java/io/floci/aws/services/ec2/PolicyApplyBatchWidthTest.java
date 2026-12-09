package io.floci.aws.services.ec2;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PolicyApplyBatchWidthTest {

    private static int peakConcurrency(int operations, Integer width) {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        List<Runnable> work = new ArrayList<>();
        for (int index = 0; index < operations; index++) {
            work.add(() -> {
                peak.accumulateAndGet(running.incrementAndGet(), Math::max);
                try {
                    Thread.sleep(50);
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
        assertEquals(12, peakConcurrency(48, 12));
    }

    @Test
    void theDefaultAndANonPositiveWidthKeepFourWorkers() {
        assertEquals(PolicyApplyBatch.DEFAULT_WORKERS, peakConcurrency(24, null));
        assertEquals(PolicyApplyBatch.DEFAULT_WORKERS, peakConcurrency(24, 0));
    }

    @Test
    void aWidthAboveTheOperationCountStartsOneWorkerPerOperation() {
        assertEquals(3, peakConcurrency(3, 16));
    }
}
