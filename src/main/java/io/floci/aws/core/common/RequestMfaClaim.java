package io.floci.aws.core.common;

import java.time.Instant;

/**
 * The MFA a request claimed and whether this emulator could make the claim good, computed once per
 * request because a one time code is spent when it authenticates.
 *
 * @param claimed whether the request named either MFA member at all
 * @param authenticatedAt when the device was used, or null when the claim failed
 * @param failure what the claim failed for, null unless it did
 */
public record RequestMfaClaim(boolean claimed, Instant authenticatedAt, Failure failure) {

    /**
     * What an MFA claim failed for, because AWS answers each with a sentence of its own: a claim that leaves out the
     * serial or the code is one refusal, a serial that is not the caller's device another, a code that does not match
     * it a third. Every one is 403 {@code AccessDenied}, so the sentence is all a caller can tell them apart by, and
     * none echoes the serial or the code. The whitespace in them is AWS's own.
     */
    public enum Failure {

        /** The request named a serial without a code, or a code without a serial. */
        INCOMPLETE("MultiFactorAuthentication failed, must provide both MFA serial number and one time pass code."),

        /** No device of the caller's answers to the serial the request named. */
        SERIAL("MultiFactorAuthentication failed, unable to validate MFA code.  "
                + "Please verify your MFA serial number is valid and associated with this user."),

        /** The device answered, and the code was not one of its outputs or was already spent. */
        CODE("MultiFactorAuthentication failed with invalid MFA one time pass code. ");

        private final String message;

        Failure(String message) {
            this.message = message;
        }

        /** The sentence AWS answers the failure with. */
        public String message() {
            return message;
        }
    }

    /** A request that named neither member, which claims nothing and refuses nothing. */
    public static final RequestMfaClaim NONE = new RequestMfaClaim(false, null, null);

    /** A claim this emulator made good at {@code authenticatedAt}. */
    public static RequestMfaClaim authenticated(Instant authenticatedAt) {
        return new RequestMfaClaim(true, authenticatedAt, null);
    }

    /** A claim naming a serial without a code, or a code without a serial. */
    public static RequestMfaClaim incomplete() {
        return new RequestMfaClaim(true, null, Failure.INCOMPLETE);
    }

    /** A claim naming a serial no device of the caller's answers to. */
    public static RequestMfaClaim unknownSerial() {
        return new RequestMfaClaim(true, null, Failure.SERIAL);
    }

    /** A claim whose code the caller's device did not produce, or produced for a spent step. */
    public static RequestMfaClaim invalidCode() {
        return new RequestMfaClaim(true, null, Failure.CODE);
    }

    /** A claim this emulator could not make good, which is the operation's to answer. */
    public boolean failed() {
        return claimed && authenticatedAt == null;
    }
}
