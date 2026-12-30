package io.floci.aws.services.cognitoidentity.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A stored identity. {@code logins} names the providers it has a login of, and is null for one an earlier Floci
 * stored, whose providers the links of its pool name. An identity with a login is {@code active}, also one that an
 * earlier Floci disabled with its last developer user. {@code mergedInto} is the identity that took the logins of this
 * one, or null.
 */
@RegisterForReflection
public record CognitoIdentity(String identityId, String identityPoolId, String accountId, String region,
                              Instant creationDate, Instant lastModifiedDate, boolean authenticated,
                              boolean active, List<String> developerUserIdentifiers, List<String> logins,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String mergedInto) {
    public CognitoIdentity {
        developerUserIdentifiers = developerUserIdentifiers == null ? List.of()
                : List.copyOf(developerUserIdentifiers);
        logins = logins == null ? null : List.copyOf(logins);
        active = active || logins != null && !logins.isEmpty();
    }

    /** As the identity operations answer it, a disabled one with {@link PooledIdentity#DISABLED} for its logins. */
    public PooledIdentity described() {
        List<String> disabled = mergedInto == null ? List.of(PooledIdentity.DISABLED)
                : List.of(PooledIdentity.DISABLED, region);
        return new PooledIdentity(identityId, identityPoolId, creationDate, lastModifiedDate,
                active ? logins : disabled);
    }

    public CognitoIdentity withLogins(List<String> providers) {
        return new CognitoIdentity(identityId, identityPoolId, accountId, region, creationDate, lastModifiedDate,
                authenticated, active, developerUserIdentifiers, providers, mergedInto);
    }

    /** With a login of each provider, and these users of the developer provider: no longer a guest. */
    public CognitoIdentity linked(Collection<String> providers, Collection<String> developerUsers, Instant now) {
        return new CognitoIdentity(identityId, identityPoolId, accountId, region, creationDate, now, true, active,
                joined(developerUserIdentifiers, developerUsers), joined(logins, providers), null);
    }

    /** Without a user of the developer provider, which it then names no more often than it has users. */
    public CognitoIdentity withoutDeveloperUser(String provider, String developerUser, Instant now) {
        List<String> users = new ArrayList<>(developerUserIdentifiers);
        users.remove(developerUser);
        List<String> providers = new ArrayList<>(logins);
        while (Collections.frequency(providers, provider) > users.size()) {
            providers.remove(provider);
        }
        return withLinks(users, providers, null, now);
    }

    /** With the logins of these providers alone, and its developer users. */
    public CognitoIdentity keepingProviders(List<String> providers, Instant now) {
        return withLinks(developerUserIdentifiers, providers, null, now);
    }

    /** With every login of the other, whose providers are named again, even one that this identity has already. */
    public CognitoIdentity withLoginsOf(CognitoIdentity other, Instant now) {
        List<String> providers = new ArrayList<>(logins);
        providers.addAll(other.logins);
        return withLinks(joined(developerUserIdentifiers, other.developerUserIdentifiers), providers, null, now);
    }

    /** Disabled, its logins being those of the {@code kept} identity now. */
    public CognitoIdentity mergedInto(CognitoIdentity kept, Instant now) {
        return withLinks(List.of(), List.of(), kept.identityId, now);
    }

    /** Losing its last login disables the identity and makes it no guest. */
    private CognitoIdentity withLinks(List<String> users, List<String> providers, String mergedInto, Instant now) {
        return new CognitoIdentity(identityId, identityPoolId, accountId, region, creationDate, now, true,
                !providers.isEmpty(), users, providers, mergedInto);
    }

    private static List<String> joined(Collection<String> held, Collection<String> added) {
        Set<String> all = new LinkedHashSet<>(held);
        all.addAll(added);
        return List.copyOf(all);
    }
}
