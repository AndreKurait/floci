package io.floci.aws.services.cognito.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * Which refresh tokens of one sign-in are still good once refresh token rotation has replaced the first. A token is
 * named by the ID its rotation gave it, and the one the sign-in issued by the empty string.
 *
 * @param current the token issued last
 * @param spent   the tokens used before it that still have a grace period, with its end in epoch milliseconds
 */
@RegisterForReflection
public record RefreshTokenFamily(String userPoolId, String current, Map<String, Long> spent) {
}
