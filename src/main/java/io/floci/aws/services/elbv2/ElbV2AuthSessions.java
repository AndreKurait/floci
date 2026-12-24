package io.floci.aws.services.elbv2;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The users a load balancer signs in. A sign-in it has sent to an identity provider is carried by the client in its
 * {@code state}, sealed, so the client can neither read nor change it, and however many are started, none takes the
 * place of another. The sessions it opened for the ones that came back are held in memory only, each found by the value
 * of its cookie, sealed as well; their table is bounded, and the oldest entry goes first. Both name the listener, the
 * rule and the action settings they were made for, so one is never honoured by another listener, rule or identity
 * provider.
 */
final class ElbV2AuthSessions {

    /** How long a user has to sign in at the identity provider before the load balancer forgets the attempt. */
    static final Duration PENDING_LIFETIME = Duration.ofMinutes(15);

    private static final int MAX_USED = 10_000;
    private static final int MAX_SESSIONS = 10_000;
    private static final int KEY_BYTES = 32;

    /**
     * A sign-in sent to an identity provider: the rule and action settings it was made for, the nonce the same browser
     * has to present, and the host and address the user was heading for.
     */
    record Pending(String ruleArn, String binding, String nonce, String host, String originalUri) {}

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
    private final ElbV2ClientSeal seal = new ElbV2ClientSeal();
    private final Set<String> used = Collections.newSetFromMap(bounded(MAX_USED));
    private final Map<String, Session> sessions = bounded(MAX_SESSIONS);

    ElbV2AuthSessions(Clock clock) {
        this.clock = clock;
    }

    /** A fresh random value for a cookie or a nonce: 256 bits, URL-safe. */
    String newKey() {
        byte[] bytes = new byte[KEY_BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** The {@code state} that carries a sign-in the listener sends to an identity provider. */
    String sealPending(String listenerArn, Pending pending) {
        return seal.seal(listenerArn, String.join("\n",
                Long.toString(clock.instant().plus(PENDING_LIFETIME).getEpochSecond()), pending.ruleArn(),
                pending.binding(), pending.nonce(), pending.host(), pending.originalUri()));
    }

    /** The sign-in {@code state} carries; null for one the listener did not issue, or whose time is over. */
    Pending openPending(String listenerArn, String state) {
        String opened = state == null ? null : seal.open(listenerArn, state);
        if (opened == null) {
            return null;
        }
        String[] fields = opened.split("\n", 6);
        return clock.instant().getEpochSecond() < Long.parseLong(fields[0])
                ? new Pending(fields[1], fields[2], fields[3], fields[4], fields[5]) : null;
    }

    /**
     * Takes a sign-in that came back: false for one that already did. Only the latest are remembered, so this keeps
     * nobody from signing in; an older one still needs the browser's nonce and a code the provider has not seen.
     */
    boolean takePending(Pending pending) {
        synchronized (used) {
            return used.add(pending.nonce());
        }
    }

    /**
     * Opens a session lasting {@code lifetime} and returns the key its cookie carries, which is a new one each time and
     * says what the session was opened for ({@link #opened}).
     */
    String addSession(String listenerArn, String ruleArn, String binding, Identity identity, Duration lifetime) {
        String key = seal.seal(sessionScope(listenerArn), ruleArn + "\n" + binding);
        Session entry = new Session(listenerArn, ruleArn, binding, identity, clock.instant().plus(lifetime));
        synchronized (sessions) {
            sessions.put(key, entry);
        }
        return key;
    }

    /**
     * Whether {@code key} is that of a session opened for the listener, rule and settings, one that has ended included:
     * it tells a user who has to sign in again from a client that never did.
     */
    boolean opened(String key, String listenerArn, String ruleArn, String binding) {
        return key != null && (ruleArn + "\n" + binding).equals(seal.open(sessionScope(listenerArn), key));
    }

    /** Keeps the key of a session apart from a {@code state} of the same listener. */
    private static String sessionScope(String listenerArn) {
        return "session\n" + listenerArn;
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

    /** Ends every session. */
    void clear() {
        synchronized (sessions) {
            sessions.clear();
        }
    }

    /** Ends the sessions of the listeners {@code listenerArn} selects. */
    void removeListeners(Predicate<String> listenerArn) {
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
