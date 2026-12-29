package io.floci.aws.core.common;

/**
 * The sentences STS refuses a session with that more than one of its token issuers needs, as AWS's evaluation suite
 * records them or AWS's API reference gives them. All but the last are AssumeRoleWithWebIdentity's for its token.
 */
public final class StsRefusals {

    /** {@code InvalidIdentityToken} for a token whose {@code alg} is {@code none}. */
    public static final String UNSIGNED = "We don't accept unsigned JWTs";
    /** {@code InvalidIdentityToken} for a token whose signature isn't of the issuer's key. */
    public static final String NOT_VALIDATED = "The web identity token provided could not be validated. See the"
            + " AssumeRoleWithWebIdentity documentation for requirements.";
    /** {@code InvalidIdentityToken} for a token that names a key its issuer doesn't publish. */
    public static final String KEY_NOT_FOUND = "Couldn't retrieve verification key from your identity provider, please"
            + " reference AssumeRoleWithWebIdentity documentation for requirements";
    /** {@code ExpiredTokenException}. */
    public static final String EXPIRED = "The web identity token that was passed is expired or is not valid. Get a new"
            + " identity token from the identity provider and then retry the request.";
    /** {@code ValidationError} for a session longer than the role's {@code MaxSessionDuration}. */
    public static final String LONGER_THAN_THE_ROLE_ALLOWS =
            "The requested DurationSeconds exceeds the MaxSessionDuration set for this role.";

    private StsRefusals() {
    }
}
