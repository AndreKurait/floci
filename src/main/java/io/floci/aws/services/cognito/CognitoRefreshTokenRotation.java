package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.services.cognito.model.RefreshTokenFamily;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.core.storage.StorageBackend;

import java.time.Clock;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * An app client's {@code RefreshTokenRotation}: with it on, "a successful request immediately invalidates the submitted
 * refresh token" and answers with a new one, but for a grace period of up to 60 seconds in which the submitted token
 * can be used again (<a href="https://docs.aws.amazon.com/cognito-user-identity-pools/latest/APIReference/API_RefreshTokenRotationType.html">
 * RefreshTokenRotationType</a>). The refresh tokens of one sign-in form a family, in which only the token issued last
 * and those in their grace period are good: a token issued for a retry takes the place of what the first try got.
 */
final class CognitoRefreshTokenRotation {

    private static final String ENABLED = "ENABLED";
    private static final String GRACE_PERIOD = "RetryGracePeriodSeconds";
    private static final int MAX_GRACE_SECONDS = 60;
    private static final int LOCK_STRIPES = 64;
    /** The ID of the refresh token a sign-in issued, which no rotation has named. */
    private static final String SIGN_IN_TOKEN = "";
    private static final String REUSED = "Refresh token reuse detected";

    private final StorageBackend<String, RefreshTokenFamily> families;
    private final Clock clock;
    private final StripedLocks locks = new StripedLocks(LOCK_STRIPES);

    CognitoRefreshTokenRotation(StorageBackend<String, RefreshTokenFamily> families, Clock clock) {
        this.families = families;
        this.clock = clock;
    }

    static boolean enabled(UserPoolClient client) {
        return client != null && enabled(client.getRefreshTokenRotation());
    }

    private static boolean enabled(Map<String, Object> rotation) {
        return rotation != null && ENABLED.equals(rotation.get("Feature"));
    }

    /**
     * The setting a create or an update of an app client stores, or null when the request has none. AWS doesn't let a
     * client that rotates its refresh tokens list {@code ALLOW_REFRESH_TOKEN_AUTH}, whose flow has no rotation.
     */
    static Map<String, Object> checked(Map<String, Object> requested, List<String> explicitAuthFlows) {
        if (requested == null || requested.isEmpty()) {
            return null;
        }
        Map<String, Object> rotation = new LinkedHashMap<>(requested);
        Object feature = rotation.get("Feature");
        if (feature == null) {
            throw invalid("Value null at 'refreshTokenRotation.feature' failed to satisfy constraint: "
                    + "Member must not be null");
        }
        if (!ENABLED.equals(feature) && !"DISABLED".equals(feature)) {
            throw invalid("Value '" + feature + "' at 'refreshTokenRotation.feature' failed to satisfy constraint: "
                    + "Member must satisfy enum value set: [ENABLED, DISABLED]");
        }
        Object grace = rotation.get(GRACE_PERIOD);
        if (grace != null) {
            rotation.put(GRACE_PERIOD, checkedGraceSeconds(grace));
        }
        if (enabled(rotation) && explicitAuthFlows != null && explicitAuthFlows.contains("ALLOW_REFRESH_TOKEN_AUTH")) {
            throw new AwsException("InvalidParameterException", "ALLOW_REFRESH_TOKEN_AUTH is not a permitted "
                    + "ExplicitAuthFlow when refresh token rotation is enabled.", 400);
        }
        return rotation;
    }

    /** A setting the client had before. One that {@link #checked} refuses today is taken as it was. */
    static Map<String, Object> former(Map<String, Object> requested) {
        try {
            return checked(requested, null);
        } catch (AwsException refusedToday) {
            return new LinkedHashMap<>(requested);
        }
    }

    private static int checkedGraceSeconds(Object value) {
        int seconds = graceSeconds(value);
        if (seconds < 0 || seconds > MAX_GRACE_SECONDS) {
            throw invalid("Value '" + value + "' at 'refreshTokenRotation.retryGracePeriodSeconds' failed to satisfy "
                    + "constraint: Member must have value "
                    + (seconds < 0 ? "greater than or equal to 0" : "less than or equal to " + MAX_GRACE_SECONDS));
        }
        return seconds;
    }

    /** A template can give the number as text. */
    private static int graceSeconds(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            throw new AwsException("SerializationException", "Expected integer or null", 400);
        }
    }

    private static AwsException invalid(String violation) {
        return SmithyValidationErrors.exception("InvalidParameterException", violation);
    }

    /** Refuses {@code REFRESH_TOKEN_AUTH} on a client that rotates its refresh tokens, as that flow issues none. */
    static void requireOff(UserPoolClient client) {
        if (enabled(client)) {
            throw new AwsException("UnsupportedOperationException",
                    "This API does not support refresh token rotation", 400);
        }
    }

    /**
     * Refuses a refresh token that a rotation has invalidated. It stays invalid when the client stops rotating.
     *
     * @param tokenId the ID its rotation gave the token, empty for the one the sign-in issued
     */
    void requireGood(String poolId, String familyId, String tokenId) {
        if (!isGood(families.get(key(poolId, familyId)).orElse(null), tokenId)) {
            throw new AwsException("RefreshTokenReuseException", REUSED, 400);
        }
    }

    /** As {@link #requireGood}, for {@code REFRESH_TOKEN_AUTH}, whose operations have no RefreshTokenReuseException. */
    void requireGoodForRefreshFlow(String poolId, String familyId, String tokenId) {
        if (!isGood(families.get(key(poolId, familyId)).orElse(null), tokenId)) {
            throw new AwsException("NotAuthorizedException", REUSED, 400);
        }
    }

    private boolean isGood(RefreshTokenFamily family, String tokenId) {
        if (family == null) {
            return SIGN_IN_TOKEN.equals(tokenId);
        }
        return tokenId.equals(family.current())
                || clock.millis() < family.spent().getOrDefault(tokenId, Long.MIN_VALUE);
    }

    /**
     * Spends a refresh token and gives the ID of the one that takes its place. Of two requests with the same token at
     * once, without a grace period, one is refused. A token used again in its grace period keeps the end that period
     * has, and what the sign-in was issued since is superseded.
     */
    String rotate(UserPoolClient client, String poolId, String familyId, String tokenId) {
        String key = key(poolId, familyId);
        synchronized (locks.lockFor(key)) {
            requireGood(poolId, familyId, tokenId);
            RefreshTokenFamily family = families.get(key).orElse(null);
            Map<String, Long> spent = new HashMap<>();
            if (family != null && !tokenId.equals(family.current())) {
                spent.put(tokenId, family.spent().get(tokenId));
            } else {
                long now = clock.millis();
                if (family != null) {
                    spent.putAll(family.spent());
                    spent.values().removeIf(end -> end <= now);
                }
                spent.put(tokenId, now + graceMillis(client));
            }
            String next = UUID.randomUUID().toString();
            families.put(key, new RefreshTokenFamily(poolId, next, spent));
            return next;
        }
    }

    private static long graceMillis(UserPoolClient client) {
        Object grace = enabled(client) ? client.getRefreshTokenRotation().get(GRACE_PERIOD) : null;
        // A client stored before the range was checked can have a longer one.
        return grace == null ? 0L : Math.min(graceSeconds(grace), MAX_GRACE_SECONDS) * 1000L;
    }

    /** Forgets the families of a deleted pool, whose refresh tokens nothing can verify any more. */
    void deletePool(String poolId) {
        // A pool ID is chosen by the caller and may contain the separator, so the record says whose it is.
        families.keys().stream()
                .filter(key -> key.startsWith(key(poolId, "")))
                .filter(key -> families.get(key).map(family -> poolId.equals(family.userPoolId())).orElse(false))
                .toList()
                .forEach(families::delete);
    }

    private static String key(String poolId, String familyId) {
        return poolId + "::" + familyId;
    }
}
