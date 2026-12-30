package io.floci.aws.services.elasticache.container;

import io.floci.aws.core.common.RegionResolver;

import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The id a cache's container and proxy go by. A cache's own id is unique only within its account, so the id of every
 * account but the default one is put before it, separated by an underscore. A cache of the default account whose own id
 * reads that way has the default account's before it too.
 */
public final class CacheRuntimeIds {

    private static final Pattern WITH_ACCOUNT = Pattern.compile("(\\d{12})_(.+)");

    private CacheRuntimeIds() {
    }

    /** The runtime id of a cache of {@code accountId}, or of the default account when that is null. */
    public static String of(RegionResolver regionResolver, String accountId, String cacheId) {
        String owner = accountId == null ? regionResolver.getDefaultAccountId() : accountId;
        boolean bare = Objects.equals(owner, regionResolver.getDefaultAccountId())
                && !WITH_ACCOUNT.matcher(cacheId).matches();
        return bare ? cacheId : owner + "_" + cacheId;
    }

    /** The account whose cache runs under {@code runtimeId}. */
    static String accountId(RegionResolver regionResolver, String runtimeId) {
        Matcher named = WITH_ACCOUNT.matcher(runtimeId);
        return named.matches() ? named.group(1) : regionResolver.getDefaultAccountId();
    }

    /** The id its owner knows the cache under {@code runtimeId} by. */
    public static String cacheId(String runtimeId) {
        Matcher named = WITH_ACCOUNT.matcher(runtimeId);
        return named.matches() ? named.group(2) : runtimeId;
    }
}
