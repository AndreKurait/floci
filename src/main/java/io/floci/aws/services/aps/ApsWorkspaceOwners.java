package io.floci.aws.services.aps;

import io.floci.aws.core.common.RequestContext;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.Unremovable;
import jakarta.enterprise.context.RequestScoped;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Keeps the account a shared workspace is decided in stable between IAM evaluation and the data plane in the same API
 * request: the enforcement filter decides a request naming another account's workspace on the ARN of the account
 * that holds it ({@link ApsResourcePolicyProvider#resolveResourceArn}), and the data plane serves the tenant of that
 * same account, read once, so no workspace made or deleted in between can send the request to a tenant it was never
 * decided on. Work that is no API request ({@link RequestContext#isApiRequest}) reads the holder as it stands. Looked up
 * rather than injected, as {@code KmsAliasReads} is, and kept although no bean injects it.
 */
@RequestScoped
@Unremovable
public class ApsWorkspaceOwners {

    record Key(String callerAccount, String region, String workspaceId) {
    }

    /** A null account records that no other account held the workspace alone when the request first read it. */
    private record Read(String account) {
    }

    private final Map<Key, Read> reads = new ConcurrentHashMap<>();

    /**
     * The account other than {@code callerAccount} that alone holds {@code workspaceId} in {@code region}, as
     * {@code lookup} reads it the first time the API request being served asks, or as it stands outside one.
     */
    static Optional<String> holder(String callerAccount, String region, String workspaceId,
                                   Supplier<Optional<String>> lookup) {
        Optional<ApsWorkspaceOwners> served = inScope();
        return served.isEmpty() ? lookup.get()
                : served.get().read(new Key(callerAccount, region, workspaceId), lookup);
    }

    /**
     * The account {@link #holder} decided for the API request being served, never read anew: empty when the request
     * decided none (it named the caller's own workspace, or none another account alone holds, or it was not decided
     * on a shared workspace at all), and outside an API request.
     */
    static Optional<String> decided(String callerAccount, String region, String workspaceId) {
        return inScope().flatMap(served -> served.recorded(new Key(callerAccount, region, workspaceId)));
    }

    Optional<String> recorded(Key key) {
        return Optional.ofNullable(reads.get(key)).map(Read::account);
    }

    // Called on the bean's client proxy, which hands a method call, never a field, to the request's own instance.
    Optional<String> read(Key key, Supplier<Optional<String>> lookup) {
        return Optional.ofNullable(reads.computeIfAbsent(key, ignored -> new Read(lookup.get().orElse(null)))
                .account());
    }

    /** The active API request's reads, none outside one. */
    private static Optional<ApsWorkspaceOwners> inScope() {
        ArcContainer container = Arc.container();
        if (container == null || !container.isRunning() || !container.requestContext().isActive()
                || !container.instance(RequestContext.class).get().isApiRequest()) {
            return Optional.empty();
        }
        return Optional.of(container.instance(ApsWorkspaceOwners.class).get());
    }
}
