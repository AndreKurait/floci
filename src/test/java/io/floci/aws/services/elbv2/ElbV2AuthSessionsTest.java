package io.floci.aws.services.elbv2;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class ElbV2AuthSessionsTest {
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
    private final Clock clock = new Clock() {
        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    };
    private final ElbV2AuthSessions sessions = new ElbV2AuthSessions(clock);

    @Test
    void aStateIsGoodForOneTakeAndNamesTheRuleThatStartedTheSignIn() {
        String state = sessions.addPending("listener", "rule", "binding", "nonce", "https://h/cb", "/p?q=1", "h");

        ElbV2AuthSessions.Pending first = sessions.takePending(state);

        assertNotNull(first);
        assertEquals("rule", first.ruleArn());
        assertEquals("/p?q=1", first.originalUri());
        assertNull(sessions.takePending(state));
        assertNull(sessions.takePending("never-issued"));
    }

    @Test
    void aStateNotUsedWithinItsLifetimeIsGone() {
        String state = sessions.addPending("listener", "rule", "binding", "nonce", "https://h/cb", "/", "h");

        now.set(now.get().plus(ElbV2AuthSessions.PENDING_LIFETIME).plusSeconds(1));

        assertNull(sessions.takePending(state));
    }

    @Test
    void aSessionEndsWhenItsTimeoutPasses() {
        String key = sessions.addSession("listener", "rule", "binding", "{}", "token", Duration.ofSeconds(60));

        assertNotNull(sessions.findSession(key));
        now.set(now.get().plusSeconds(61));

        assertNull(sessions.findSession(key));
    }

    @Test
    void keysAreUniqueAndTheSessionsOfADeletedListenerAreRemoved() {
        String kept = sessions.addSession("kept", "rule", "binding", "{}", "token", Duration.ofHours(1));
        String removed = sessions.addSession("gone", "rule", "binding", "{}", "token", Duration.ofHours(1));

        sessions.removeListeners(Set.of("gone")::contains);

        assertNotEquals(kept, removed);
        assertNotNull(sessions.findSession(kept));
        assertNull(sessions.findSession(removed));
    }
}
