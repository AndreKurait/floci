package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RepeatedWarningsTest {

    private static final String LISTENER = "arn:aws:elasticloadbalancing:us-east-1:000000000000:listener/net/nlb/1/2";

    private final AtomicLong now = new AtomicLong(1_000_000_000L);
    private final RepeatedWarnings<Target> log = new RepeatedWarnings<>(now::get);

    private record Target(String listener, String host, int port, String path) {
    }

    @Test
    void aHundredFailuresToOneTargetInAWindowWarnOnceAndCountTheRestIntoTheNextWarning() {
        int warnings = 0;
        int debugs = 0;
        for (int failure = 0; failure < 100; failure++) {
            RepeatedWarnings.Decision decision = log.record(new Target(LISTENER, "10.0.1.5", 8443, "namespace proxy"));
            if (decision.warn()) {
                warnings++;
                assertEquals(0, decision.suppressed(), "the first warning has nothing before it to count");
                assertEquals("", decision.more());
            } else {
                debugs++;
            }
            now.addAndGet(Duration.ofMillis(100).toNanos());
        }
        assertEquals(1, warnings);
        assertEquals(99, debugs);

        now.addAndGet(RepeatedWarnings.WINDOW.toNanos());
        RepeatedWarnings.Decision next = log.record(new Target(LISTENER, "10.0.1.5", 8443, "namespace proxy"));
        assertTrue(next.warn(), "the window's expiry lets the next failure warn again");
        assertEquals(99, next.suppressed(), "and that warning names the failures logged at debug meanwhile");
        assertEquals(" (and 99 more since the previous warning)", next.more());

        RepeatedWarnings.Decision after = log.record(new Target(LISTENER, "10.0.1.5", 8443, "namespace proxy"));
        assertFalse(after.warn(), "a new window has begun");
    }

    @Test
    void aWindowLastsExactlyItsLength() {
        assertTrue(log.record(new Target(LISTENER, "10.0.1.5", 8443, "direct")).warn());
        now.addAndGet(RepeatedWarnings.WINDOW.toNanos() - 1);
        assertFalse(log.record(new Target(LISTENER, "10.0.1.5", 8443, "direct")).warn());
        now.addAndGet(1);
        RepeatedWarnings.Decision expired = log.record(new Target(LISTENER, "10.0.1.5", 8443, "direct"));
        assertTrue(expired.warn());
        assertEquals(1, expired.suppressed());
    }

    @Test
    void eachListenerTargetAndPathHasItsOwnWindow() {
        assertTrue(log.record(new Target(LISTENER, "10.0.1.5", 8443, "direct")).warn());
        assertTrue(log.record(new Target(LISTENER, "10.0.1.6", 8443, "direct")).warn(), "another target host");
        assertTrue(log.record(new Target(LISTENER, "10.0.1.5", 9443, "direct")).warn(), "another target port");
        assertTrue(log.record(new Target(LISTENER, "10.0.1.5", 8443, "namespace proxy")).warn(), "another path");
        assertTrue(log.record(new Target(LISTENER + "x", "10.0.1.5", 8443, "direct")).warn(), "another listener");
        assertFalse(log.record(new Target(LISTENER, "10.0.1.5", 8443, "direct")).warn());
    }

    @Test
    void theKeysItTracksAreBoundedAndExpiredOnesMakeRoom() {
        for (int target = 0; target < RepeatedWarnings.MAX_KEYS; target++) {
            assertTrue(log.record(new Target(LISTENER, "10.1.0.1", target, "direct")).warn());
        }
        // Past the bound a new key still warns, untracked, so its next failure warns too.
        assertTrue(log.record(new Target(LISTENER, "10.2.0.1", 1, "direct")).warn());
        assertTrue(log.record(new Target(LISTENER, "10.2.0.1", 1, "direct")).warn());

        // Once the tracked windows have expired they make room, and the new key is tracked again.
        now.addAndGet(RepeatedWarnings.WINDOW.toNanos());
        assertTrue(log.record(new Target(LISTENER, "10.2.0.1", 1, "direct")).warn());
        assertFalse(log.record(new Target(LISTENER, "10.2.0.1", 1, "direct")).warn());
    }
}
