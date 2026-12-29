package io.floci.aws.services.sns;

import java.time.Clock;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The {@code SequenceNumber} of the messages published to FIFO topics. The SNS API reference calls it "a large,
 * non-consecutive number" that "continues to increase for each MessageGroupId". It follows the clock, so it goes on
 * rising after a restart, and has the 20 digits of the numbers SNS gives.
 */
final class SnsSequenceNumbers {

    private final Clock clock;
    private final AtomicLong last = new AtomicLong();

    SnsSequenceNumbers(Clock clock) {
        this.clock = clock;
    }

    String next() {
        return "1%019d".formatted(last.updateAndGet(before -> Math.max(before + 1, clock.millis() * 1000)));
    }
}
