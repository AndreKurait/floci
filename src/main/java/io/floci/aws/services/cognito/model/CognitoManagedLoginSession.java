package io.floci.aws.services.cognito.model;

import java.time.Instant;

/**
 * A browser's managed login session, which lets {@code /oauth2/authorize} skip the sign-in form.
 * {@code username} is the user's canonical username, not the alias they typed. {@code authTime} is
 * when the user signed in, which every token issued through the session carries as {@code auth_time}.
 */
public record CognitoManagedLoginSession(String userPoolId, String username, Instant authTime, Instant expiresAt,
                                         String subject) {

    /** A session recorded before subjects were: its user is matched by name and by when it was signed in. */
    public CognitoManagedLoginSession(String userPoolId, String username, Instant authTime, Instant expiresAt) {
        this(userPoolId, username, authTime, expiresAt, null);
    }
}
