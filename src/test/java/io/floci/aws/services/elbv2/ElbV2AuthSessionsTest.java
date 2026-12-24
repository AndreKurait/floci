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
    private static final ElbV2AuthSessions.Identity IDENTITY = new ElbV2AuthSessions.Identity(
            "user", "{}", "issuer", "token", Instant.parse("2026-01-01T00:00:30Z"), "refresh");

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
        String key = sessions.addSession("listener", "rule", "binding", IDENTITY, Duration.ofSeconds(60));

        assertNotNull(sessions.findSession(key));
        now.set(now.get().plusSeconds(61));

        assertNull(sessions.findSession(key));
    }

    @Test
    void aRenewedSessionEndsWhenItWouldHaveAndOneThatWasRemovedStaysGone() {
        String key = sessions.addSession("listener", "rule", "binding", IDENTITY, Duration.ofSeconds(60));
        ElbV2AuthSessions.Session first = sessions.findSession(key);
        ElbV2AuthSessions.Identity next = new ElbV2AuthSessions.Identity(
                "user", "{}", "issuer", "token-2", Instant.parse("2026-01-01T09:00:00Z"), "refresh-2");
        now.set(now.get().plusSeconds(40));

        ElbV2AuthSessions.Session renewed = sessions.renewSession(key, first, next);

        assertEquals(first.expires(), renewed.expires());
        assertEquals("token-2", sessions.findSession(key).identity().accessToken());
        assertNull(sessions.renewSession(key, first, next));
        sessions.endSession(key, first);
        assertNotNull(sessions.findSession(key));
        sessions.endSession(key, renewed);
        assertNull(sessions.findSession(key));
        assertNull(sessions.renewSession(key, renewed, next));
    }

    @Test
    void keysAreUniqueAndTheSessionsOfADeletedListenerAreRemoved() {
        String kept = sessions.addSession("kept", "rule", "binding", IDENTITY, Duration.ofHours(1));
        String removed = sessions.addSession("gone", "rule", "binding", IDENTITY, Duration.ofHours(1));

        sessions.removeListeners(Set.of("gone")::contains);

        assertNotEquals(kept, removed);
        assertNotNull(sessions.findSession(kept));
        assertNull(sessions.findSession(removed));
    }
}
