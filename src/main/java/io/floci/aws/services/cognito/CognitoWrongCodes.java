package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.function.Supplier;

/**
 * Limits the wrong codes a user may present within an hour, however many codes were sent meanwhile. Past the limit no
 * code is taken, the right one neither, until the first of the wrong ones is an hour old. AWS counts the requests of
 * each {@link Operation} per user and hour (https://docs.aws.amazon.com/cognito/latest/developerguide/quotas.html);
 * here a right code does not count.
 *
 * <p>The counts are in memory, like those of {@link CognitoPasswordLockout}, so a restart ends every limit.
 */
final class CognitoWrongCodes {
    static final int MAX_UNKNOWN_USERS = 4_096;
    private static final Duration WINDOW = Duration.ofHours(1);

    /** AWS's quota of each: ConfirmForgotPassword's is 5 to 20, by the risk AWS sees in the request. */
    enum Operation {
        CONFIRM_FORGOT_PASSWORD(20),
        CONFIRM_SIGN_UP(15),
        VERIFY_USER_ATTRIBUTE(15);

        private final int limit;

        Operation(int limit) {
            this.limit = limit;
        }
    }

    private final Clock clock;
    /** By operation, pool and sub, so that a user made again under the name starts without wrong codes. */
    private final LinkedHashMap<String, Deque<Instant>> users = new LinkedHashMap<>();
    /** By operation, pool and name. Past the cap the oldest makes room, never a real user's count. */
    private final LinkedHashMap<String, Deque<Instant>> unknownUsers = new LinkedHashMap<>();

    CognitoWrongCodes(Clock clock) {
        this.clock = clock;
    }

    /** Runs {@code redemption}, which refuses a wrong code, unless {@code subject} has presented too many of them. */
    <T> T redeem(Operation operation, String userPoolId, String subject, Supplier<T> redemption) {
        return redeem(users, operation, key(operation, userPoolId, subject), redemption);
    }

    /** As {@link #redeem}, for a user the pool does not have and whose client hides that. */
    <T> T redeemOfUnknownUser(Operation operation, String userPoolId, String signInKey, Supplier<T> redemption) {
        return redeem(unknownUsers, operation, key(operation, userPoolId, signInKey), redemption);
    }

    /** The wrong codes of the last hour, the one being redeemed included. */
    int count(Operation operation, String userPoolId, String subject) {
        synchronized (users) {
            Deque<Instant> wrong = users.get(key(operation, userPoolId, subject));
            return wrong == null ? 0 : wrong.size();
        }
    }

    private static String key(Operation operation, String userPoolId, String user) {
        return operation + "/" + userPoolId + "/" + user;
    }

    private <T> T redeem(LinkedHashMap<String, Deque<Instant>> kept, Operation operation, String key,
                         Supplier<T> redemption) {
        // Counted first and taken back unless the code was wrong, so that requests made at once keep the limit too.
        Instant now = clock.instant();
        synchronized (kept) {
            count(kept, key, operation.limit, now);
            if (kept == unknownUsers && kept.size() > MAX_UNKNOWN_USERS) {
                kept.pollFirstEntry();
            }
        }
        boolean wrong = false;
        try {
            return redemption.get();
        } catch (AwsException e) {
            wrong = "CodeMismatchException".equals(e.getErrorCode())
                    || "ExpiredCodeException".equals(e.getErrorCode());
            throw e;
        } finally {
            if (!wrong) {
                synchronized (kept) {
                    takeBack(kept, key, now);
                }
            }
        }
    }

    private static void count(LinkedHashMap<String, Deque<Instant>> kept, String key, int limit, Instant now) {
        kept.values().removeIf(wrong -> isOver(wrong.getLast(), now));
        Deque<Instant> wrong = kept.computeIfAbsent(key, unused -> new ArrayDeque<>());
        while (!wrong.isEmpty() && isOver(wrong.getFirst(), now)) {
            wrong.removeFirst();
        }
        if (wrong.size() >= limit) {
            throw CognitoErrors.attemptLimitExceeded();
        }
        wrong.addLast(now);
    }

    private static boolean isOver(Instant attempt, Instant now) {
        return !now.isBefore(attempt.plus(WINDOW));
    }

    private static void takeBack(LinkedHashMap<String, Deque<Instant>> kept, String key, Instant attempt) {
        Deque<Instant> wrong = kept.get(key);
        if (wrong != null && wrong.removeLastOccurrence(attempt) && wrong.isEmpty()) {
            kept.remove(key);
        }
    }
}
