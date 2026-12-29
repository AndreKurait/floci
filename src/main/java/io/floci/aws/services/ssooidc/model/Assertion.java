package io.floci.aws.services.ssooidc.model;

/**
 * A verified assertion of a JWT Bearer grant: the identity store user it is of, the ID its {@code jti} gives it, null
 * without that claim, and its {@code exp}.
 */
public record Assertion(String userId, String id, long expiresAtEpochSeconds) {}
