package io.floci.aws.services.cognitoidentity.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A stored identity. {@code logins} names the providers it has a login of, and is null for one an earlier Floci
 * stored, whose providers the links of its pool name. An identity with a login is {@code active}, also one that an
 * earlier Floci disabled with its last developer user.
 */
@RegisterForReflection
public record CognitoIdentity(String identityId, String identityPoolId, String accountId, String region,
                              Instant creationDate, Instant lastModifiedDate, boolean authenticated,
                              boolean active, List<String> developerUserIdentifiers, List<String> logins) {
    public CognitoIdentity {
        developerUserIdentifiers = developerUserIdentifiers == null ? List.of()
                : List.copyOf(developerUserIdentifiers);
        logins = logins == null ? null : List.copyOf(logins);
        active = active || logins != null && !logins.isEmpty();
    }

    /** As the identity operations answer it. */
    public PooledIdentity described() {
        return new PooledIdentity(identityId, identityPoolId, creationDate, lastModifiedDate, logins);
    }

    public CognitoIdentity withLogins(List<String> providers) {
        return new CognitoIdentity(identityId, identityPoolId, accountId, region, creationDate, lastModifiedDate,
                authenticated, active, developerUserIdentifiers, providers);
    }

    /** With a login of each provider, and these users of the developer provider: no longer a guest. */
    public CognitoIdentity linked(Collection<String> providers, Collection<String> developerUsers, Instant now) {
        return new CognitoIdentity(identityId, identityPoolId, accountId, region, creationDate, now, true, active,
                joined(developerUserIdentifiers, developerUsers), joined(logins, providers));
    }

    /** Without a user of the developer provider. Losing its last login disables the identity and makes it no guest. */
    public CognitoIdentity withoutDeveloperUser(String provider, String developerUser, Instant now) {
        List<String> users = new ArrayList<>(developerUserIdentifiers);
        users.remove(developerUser);
        List<String> providers = new ArrayList<>(logins);
        if (users.isEmpty()) {
            providers.remove(provider);
        }
        return new CognitoIdentity(identityId, identityPoolId, accountId, region, creationDate, now, true,
                !providers.isEmpty(), users, providers);
    }

    private static List<String> joined(Collection<String> held, Collection<String> added) {
        Set<String> all = new LinkedHashSet<>(held);
        all.addAll(added);
        return List.copyOf(all);
    }
}
