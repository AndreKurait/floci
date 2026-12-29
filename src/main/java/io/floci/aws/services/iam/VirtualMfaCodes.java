package io.floci.aws.services.iam;

import io.floci.aws.core.common.Totp;

import java.time.Instant;
import java.util.OptionalLong;

/**
 * The one authentication-code rule specific to IAM. EnableMFADevice and ResyncMFADevice each take
 * two codes, and AWS asks for the second to be "a subsequent authentication code", so the pair has
 * to be consecutive outputs of the device's seed. Checking each code on its own would accept the
 * same code submitted twice, which no real authenticator would produce.
 *
 * <p>The seed and the code arithmetic itself are {@link Totp}, shared with Cognito's
 * software-token MFA.
 */
final class VirtualMfaCodes {

    private VirtualMfaCodes() {
    }

    /**
     * The step {@code code2} was generated for, where {@code code1} and {@code code2} are two consecutive
     * passwords from {@code base32Seed}, with the pair allowed to start up to {@code driftSteps} windows either
     * side of the one current at {@code now}. Empty where they are none, or where the first is of
     * {@code spentStep}, the last step the device was used with, or of one before it; null spends none.
     */
    static OptionalLong stepOfConsecutiveCodes(String base32Seed, String code1, String code2,
                                               int driftSteps, Instant now, Long spentStep) {
        if (base32Seed == null || !Totp.isSixDigits(code1) || !Totp.isSixDigits(code2)) {
            return OptionalLong.empty();
        }
        long current = Totp.stepAt(now);
        // The pair is read as (previous window, current window), so the undrifted case has code1
        // one step back; drift widens the search symmetrically around that.
        for (long offset = -driftSteps - 1; offset <= driftSteps - 1; offset++) {
            long first = current + offset;
            if ((spentStep == null || first > spentStep)
                    && Totp.codeEquals(Totp.codeAt(base32Seed, first), code1)
                    && Totp.codeEquals(Totp.codeAt(base32Seed, first + 1), code2)) {
                return OptionalLong.of(first + 1);
            }
        }
        return OptionalLong.empty();
    }
}
