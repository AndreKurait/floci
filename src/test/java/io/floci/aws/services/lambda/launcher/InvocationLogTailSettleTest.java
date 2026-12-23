package io.floci.aws.services.lambda.launcher;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The settling read of a log tail, on a source that grows between reads, with no real pauses. */
class InvocationLogTailSettleTest {

    /** A source that gives each value in turn, then keeps giving the last one. */
    private static Supplier<String> growingBetweenReads(String... values) {
        AtomicInteger next = new AtomicInteger();
        return () -> values[Math.min(next.getAndIncrement(), values.length - 1)];
    }

    @Test
    void aTailThatAgreesWithItsNextReadIsSettledAfterOneGap() {
        List<Long> pauses = new ArrayList<>();

        String tail = InvocationLogTail.settled(growingBetweenReads("a", "a"), pauses::add);

        assertEquals("a", tail);
        assertEquals(List.of(InvocationLogTail.SETTLE_GAP_MILLIS), pauses);
    }

    @Test
    void outputThatArrivesAfterTheFirstReadIsWaitedFor() {
        List<Long> pauses = new ArrayList<>();

        String tail = InvocationLogTail.settled(growingBetweenReads("a", "a b", "a b c", "a b c"), pauses::add);

        assertEquals("a b c", tail);
        assertEquals(3, pauses.size());
    }

    @Test
    void aTailThatKeepsGrowingIsCutOffAfterTheGapsAndReturnsTheLatestRead() {
        AtomicInteger reads = new AtomicInteger();
        List<Long> pauses = new ArrayList<>();

        String tail = InvocationLogTail.settled(() -> "line " + reads.incrementAndGet(), pauses::add);

        assertEquals("line " + (InvocationLogTail.SETTLE_MAX_GAPS + 1), tail);
        assertEquals(InvocationLogTail.SETTLE_MAX_GAPS, pauses.size());
        assertEquals(InvocationLogTail.SETTLE_MAX_GAPS * InvocationLogTail.SETTLE_GAP_MILLIS,
                pauses.stream().mapToLong(Long::longValue).sum());
    }

    @Test
    void anInterruptReturnsTheLatestReadAndKeepsTheInterruptStatus() {
        try {
            String tail = InvocationLogTail.settled(growingBetweenReads("a", "a b"), millis -> {
                throw new InterruptedException();
            });

            assertEquals("a", tail);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            assertTrue(Thread.interrupted());
        }
    }

    @Test
    void aLaterReadThatFailsKeepsTheEarlierRead() {
        AtomicInteger reads = new AtomicInteger();
        Supplier<String> source = () -> {
            if (reads.incrementAndGet() > 1) {
                throw new IllegalStateException("log driver unavailable");
            }
            return "first";
        };

        assertEquals("first", InvocationLogTail.settled(source, millis -> { }));
    }

    @Test
    void aFirstReadThatFailsPropagates() {
        assertThrows(IllegalStateException.class, () -> InvocationLogTail.settled(() -> {
            throw new IllegalStateException("log driver unavailable");
        }, millis -> { }));
    }

    @Test
    void eachGapIsFollowedByExactlyOneRead() {
        AtomicInteger reads = new AtomicInteger();
        List<Long> pauses = new ArrayList<>();

        InvocationLogTail.settled(() -> {
            reads.incrementAndGet();
            return "stable";
        }, pauses::add);

        assertFalse(pauses.isEmpty());
        assertEquals(pauses.size() + 1, reads.get());
    }
}
