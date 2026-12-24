package io.floci.aws.services.elbv2;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    private static final ElbV2AuthSessions.Pending PENDING =
            new ElbV2AuthSessions.Pending("rule", "binding", "nonce", "h", "/p?q=1");

    @Test
    void aStateCarriesTheSignInToTheListenerThatIssuedItAndIsTakenOnce() {
        String state = sessions.sealPending("listener", PENDING);

        assertEquals(PENDING, sessions.openPending("listener", state));
        assertNull(sessions.openPending("other", state));
        assertNull(new ElbV2AuthSessions(clock).openPending("listener", state));
        assertNull(sessions.openPending("listener", "never-issued"));
        assertNull(sessions.openPending("listener", null));
        assertTrue(sessions.takePending(PENDING));
        assertFalse(sessions.takePending(PENDING));
    }

    @Test
    void aStateNotUsedWithinItsLifetimeIsGone() {
        String state = sessions.sealPending("listener", PENDING);

        now.set(now.get().plus(ElbV2AuthSessions.PENDING_LIFETIME).plusSeconds(1));

        assertNull(sessions.openPending("listener", state));
    }

    @Test
    void aSessionEndsWhenItsTimeoutPasses() {
        String key = sessions.addSession("listener", "rule", "binding", IDENTITY, Duration.ofSeconds(60));

        assertNotNull(sessions.findSession(key));
        now.set(now.get().plusSeconds(61));

        assertNull(sessions.findSession(key));
        assertTrue(sessions.opened(key, "listener", "rule", "binding"));
    }

    @Test
    void aKeyShowsASessionOfItsOwnListenerRuleAndSettingsAlone() {
        String key = sessions.addSession("listener", "rule", "binding", IDENTITY, Duration.ofSeconds(60));
        String changed = (key.charAt(0) == 'A' ? 'B' : 'A') + key.substring(1);
        String state = sessions.sealPending("listener", PENDING);

        assertFalse(sessions.opened(key, "other", "rule", "binding"));
        assertFalse(sessions.opened(key, "listener", "other", "binding"));
        assertFalse(sessions.opened(key, "listener", "rule", "other"));
        assertFalse(new ElbV2AuthSessions(clock).opened(key, "listener", "rule", "binding"));
        for (String notASession : Arrays.asList(changed, state, "never-issued", null)) {
            assertFalse(sessions.opened(notASession, "listener", "rule", "binding"), notASession);
        }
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
