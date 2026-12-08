package io.floci.aws.core.common;

import io.floci.aws.testing.TestTime;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LogDeliveryBufferTest {

    private static final Instant NOW = Instant.parse("2026-12-06T10:20:30Z");

    private final List<String> written = new ArrayList<>();
    private final LogDeliveryBuffer<String, String> buffer = new LogDeliveryBuffer<>("test-log-delivery", false, 60,
            Clock.fixed(NOW, ZoneOffset.UTC), 2, log -> "records of " + log,
            (log, records, now) -> written.add(log + "=" + records + "@" + now));

    @Test
    void eachLogsRecordsAreWrittenOnceAtTheDeliveryTime() {
        buffer.record("a", "1");
        buffer.record("b", "2");
        buffer.record("a", "3");

        buffer.deliver();
        buffer.deliver();

        assertEquals(List.of("a=[1, 3]@" + NOW, "b=[2]@" + NOW), written.stream().sorted().toList());
    }

    @Test
    void recordsBeyondTheCapAreDroppedPerLog() {
        buffer.record("a", "1");
        buffer.record("a", "2");
        buffer.record("a", "3");
        buffer.record("b", "4");

        buffer.deliver();

        assertEquals(List.of("a=[1, 2]@" + NOW, "b=[4]@" + NOW), written.stream().sorted().toList());
        buffer.record("a", "5");
        buffer.deliver();
        assertEquals("a=[5]@" + NOW, written.get(2));
    }

    @Test
    void theLastDeliveryWritesWhatIsLeft() {
        buffer.record("a", "1");

        buffer.deliverAndStop();

        assertEquals(List.of("a=[1]@" + NOW), written);
    }

    @Test
    void clearedRecordsAreNeverWritten() {
        buffer.record("a", "1");

        buffer.pause();
        buffer.clear();
        buffer.resume();
        buffer.deliver();

        assertEquals(List.of(), written);
    }

    @Test
    void aSlowLogCannotBackdateRecordsDeliveredForAnotherLog() {
        TestTime time = TestTime.create();
        AtomicReference<LogDeliveryBuffer<String, String>> delivery = new AtomicReference<>();
        AtomicReference<String> firstLog = new AtomicReference<>();
        Map<String, Instant> deliveredAt = new HashMap<>();
        Map<String, List<String>> deliveredRecords = new HashMap<>();
        LogDeliveryBuffer<String, String> logs = new LogDeliveryBuffer<>("delivery-time", false, 60,
                time.clock(), 10, log -> log, (log, records, now) -> {
                    deliveredAt.put(log, now);
                    deliveredRecords.put(log, List.copyOf(records));
                    if (firstLog.compareAndSet(null, log)) {
                        // Another request lands while the first bucket's writer is busy. The second
                        // bucket must be timestamped when it is drained, after that request arrived.
                        time.advance(Duration.ofMinutes(1));
                        delivery.get().record("a".equals(log) ? "b" : "a", "new-request");
                    }
                });
        delivery.set(logs);
        logs.record("a", "old-a");
        logs.record("b", "old-b");

        logs.deliver();

        String secondLog = "a".equals(firstLog.get()) ? "b" : "a";
        assertTrue(deliveredRecords.get(secondLog).contains("new-request"));
        assertEquals(time.now(), deliveredAt.get(secondLog), "delivery cannot predate a record in its batch");
    }

}
