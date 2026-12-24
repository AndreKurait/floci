package io.floci.aws.services.elbv2;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Predicate;

/**
 * What a load balancer remembers about the users it signs in, in memory only: the sign-ins it has sent to an
 * identity provider and not yet seen come back, and the sessions it opened for the ones that did. Both are
 * found by an opaque random key, so a cookie or a {@code state} value carries nothing a client could edit, and
 * both name the listener, the rule and the action settings they were made for, so one is never honoured by
 * another listener, rule or identity provider. A sign-in comes back once: taking it removes it. The tables are
 * bounded, so a client that only asks to sign in cannot grow them without limit; the oldest entry goes first.
 */
final class ElbV2AuthSessions {

    /** How long a user has to sign in at the identity provider before the load balancer forgets the attempt. */
    static final Duration PENDING_LIFETIME = Duration.ofMinutes(15);

    private static final int MAX_PENDING = 10_000;
    private static final int MAX_SESSIONS = 10_000;
    private static final int KEY_BYTES = 32;

    /**
     * A sign-in sent to an identity provider: the listener, rule and action settings it was made for, the nonce
     * the same browser has to present, the callback address sent along, and where the user was heading.
     */
    record Pending(String listenerArn, String ruleArn, String binding, String nonce, String redirectUri,
                   String originalUri, String host, Instant expires) {}

    /**
     * Who the identity provider says a user is, and for how long: the claims and their subject, the access token and
     * when it ends, and the refresh token that gets another, or null when the provider gave none.
     */
    record Identity(String subject, String claimsJson, String issuer, String accessToken, Instant accessEnds,
                    String refreshToken) {}

    /** A signed-in user, and when the session ends whatever the identity provider says. */
    record Session(String listenerArn, String ruleArn, String binding, Identity identity, Instant expires) {}

    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Pending> pending = bounded(MAX_PENDING);
    private final Map<String, Session> sessions = bounded(MAX_SESSIONS);

    ElbV2AuthSessions(Clock clock) {
        this.clock = clock;
    }

    /** A fresh random value for a cookie, a nonce or a state: 256 bits, URL-safe. */
    String newKey() {
        byte[] bytes = new byte[KEY_BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** Records a sign-in sent to an identity provider and returns the {@code state} that names it. */
    String addPending(String listenerArn, String ruleArn, String binding, String nonce, String redirectUri,
                      String originalUri, String host) {
        String state = newKey();
        Pending entry = new Pending(listenerArn, ruleArn, binding, nonce, redirectUri, originalUri, host,
                clock.instant().plus(PENDING_LIFETIME));
        synchronized (pending) {
            pending.put(state, entry);
        }
        return state;
    }

    /** The sign-in {@code state} names, removed so that it comes back once; null for a state not issued or expired. */
    Pending takePending(String state) {
        if (state == null) {
            return null;
        }
        Pending entry;
        synchronized (pending) {
            entry = pending.remove(state);
        }
        return entry == null || !clock.instant().isBefore(entry.expires()) ? null : entry;
    }

    /** Opens a session lasting {@code lifetime} and returns the key its cookie carries. */
    String addSession(String listenerArn, String ruleArn, String binding, Identity identity, Duration lifetime) {
        String key = newKey();
        Session entry = new Session(listenerArn, ruleArn, binding, identity, clock.instant().plus(lifetime));
        synchronized (sessions) {
            sessions.put(key, entry);
        }
        return key;
    }

    /** The session {@code key} names, or null for a key not issued or one whose session has ended. */
    Session findSession(String key) {
        if (key == null) {
            return null;
        }
        Session entry;
        synchronized (sessions) {
            entry = sessions.get(key);
            if (entry != null && !clock.instant().isBefore(entry.expires())) {
                sessions.remove(key);
                entry = null;
            }
        }
        return entry;
    }

    /**
     * Gives the session {@code key} names the {@code identity} its provider renewed, ending when it would have. Null
     * when the session is no longer {@code current}, such as one that was removed in the meantime.
     */
    Session renewSession(String key, Session current, Identity identity) {
        Session renewed = new Session(current.listenerArn(), current.ruleArn(), current.binding(), identity,
                current.expires());
        synchronized (sessions) {
            return sessions.replace(key, current, renewed) ? renewed : null;
        }
    }

    /** Ends the session {@code key} names, unless it is no longer {@code current}. */
    void endSession(String key, Session current) {
        synchronized (sessions) {
            sessions.remove(key, current);
        }
    }

    /** Forgets everything. */
    void clear() {
        synchronized (pending) {
            pending.clear();
        }
        synchronized (sessions) {
            sessions.clear();
        }
    }

    /** Forgets the sign-ins and sessions of the listeners {@code listenerArn} selects. */
    void removeListeners(Predicate<String> listenerArn) {
        synchronized (pending) {
            pending.values().removeIf(entry -> listenerArn.test(entry.listenerArn()));
        }
        synchronized (sessions) {
            sessions.values().removeIf(entry -> listenerArn.test(entry.listenerArn()));
        }
    }

    private static <V> Map<String, V> bounded(int limit) {
        return new LinkedHashMap<>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > limit;
            }
        };
    }
}
