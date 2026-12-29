package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;

/**
 * Locks a user out after wrong passwords, as Cognito does: from the fifth failure on for 2^(n-5) seconds after n
 * failures, fifteen minutes at most. No password is taken during the lock, and an attempt then does not count. A
 * sign-in after the lock, or fifteen minutes without an attempt, starts the count anew. See AWS's "Lockout behavior
 * for failed sign-in attempts":
 * https://docs.aws.amazon.com/cognito/latest/developerguide/authentication-flow-things-to-know.html
 *
 * <p>The counts are in memory, like the sign-in sessions, so a restart ends every lock.
 */
final class CognitoPasswordLockout {
    static final int MAX_UNKNOWN_USERS = 4_096;
    private static final int FAILURES_BEFORE_LOCK = 5;
    private static final Duration LONGEST_LOCK = Duration.ofMinutes(15);
    private static final Duration QUIET_TIME = Duration.ofMinutes(15);

    private final Clock clock;
    /** By pool and sub, so that a user made again under the name starts without failures. */
    private final LinkedHashMap<String, Failures> users = new LinkedHashMap<>();
    /** By pool and name. Anyone can make names up, so past the cap the oldest makes room, never a real user's count. */
    private final LinkedHashMap<String, Failures> unknownUsers = new LinkedHashMap<>();

    private record Failures(int count, Instant lockedUntil, Instant lastAttempt) {
        boolean forgottenAt(Instant now) {
            return !now.isBefore(lastAttempt.plus(QUIET_TIME));
        }
    }

    CognitoPasswordLockout(Clock clock) {
        this.clock = clock;
    }

    /**
     * Judges one password attempt of a user. The caller compares the password first and says what came of it only by
     * this answer, so that attempts made at once are counted one after another.
     *
     * @return the refusal, or null when the password is right and the user is not locked out
     */
    AwsException judge(String userPoolId, String subject, boolean right) {
        synchronized (users) {
            return judge(users, userPoolId + "/" + subject, right);
        }
    }

    /**
     * The refusal for a user the pool does not have and whose client hides that. It is counted like an existing
     * user's: a name that is never locked out would be known not to exist.
     */
    AwsException refuseUnknownUser(String userPoolId, String signInKey) {
        String key = userPoolId + "/" + signInKey;
        synchronized (unknownUsers) {
            AwsException refusal = judge(unknownUsers, key, false);
            if (unknownUsers.size() > MAX_UNKNOWN_USERS) {
                unknownUsers.pollFirstEntry();
            }
            return refusal;
        }
    }

    private AwsException judge(LinkedHashMap<String, Failures> kept, String key, boolean right) {
        Instant now = clock.instant();
        kept.values().removeIf(failures -> failures.forgottenAt(now));
        Failures before = kept.get(key);
        if (before != null && now.isBefore(before.lockedUntil())) {
            kept.put(key, new Failures(before.count(), before.lockedUntil(), now));
            return CognitoErrors.passwordAttemptsExceeded();
        }
        if (right) {
            kept.remove(key);
            return null;
        }
        int count = before == null ? 1 : before.count() + 1;
        kept.put(key, new Failures(count, now.plus(lockAfter(count)), now));
        return CognitoErrors.incorrectCredentials();
    }

    private static Duration lockAfter(int failures) {
        int doublings = failures - FAILURES_BEFORE_LOCK;
        if (doublings < 0) {
            return Duration.ZERO;
        }
        return doublings >= 10 ? LONGEST_LOCK : Duration.ofSeconds(1L << doublings);
    }
}
