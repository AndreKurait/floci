package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The tokens an endpoint confirms its subscription with. A token confirms the subscription that holds it and no other;
 * its own form tells only which words SNS refuses one with that no subscription holds.
 */
final class SnsConfirmationTokens {

    private static final Pattern HEX = Pattern.compile("[0-9a-f]+");
    private static final int RANDOM_LENGTH = 64;
    private static final int MARK_LENGTH = 32;

    private SnsConfirmationTokens() {
    }

    /** A new token: random digits, then the mark {@link #refusal} knows it by once its subscription is gone. */
    static String issue() {
        String random = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
        return random + mark(random);
    }

    /**
     * What SNS answers for a token no subscription holds. Recorded and measured: {@code not-a-real-token} is an "Invalid
     * token", 64 times {@code a} an "Invalid parameter: Token", and the token of a subscription that was removed since
     * names one that "does not exist".
     */
    static AwsException refusal(String token) {
        if (isIssued(token)) {
            return new AwsException("NotFound", "Subscription does not exist", 404);
        }
        return new AwsException("InvalidParameter",
                HEX.matcher(token).matches() ? "Invalid parameter: Token" : "Invalid token", 400);
    }

    private static boolean isIssued(String token) {
        return token.length() == RANDOM_LENGTH + MARK_LENGTH
                && token.endsWith(mark(token.substring(0, RANDOM_LENGTH)));
    }

    private static String mark(String random) {
        return Digests.sha256Hex(random).substring(0, MARK_LENGTH);
    }
}
