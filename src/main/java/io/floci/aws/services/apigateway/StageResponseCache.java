package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.BoundedMaps;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The cached responses of REST API stages. Each stage's cache cluster has its own, as on AWS, so one stage
 * never answers from another's entries. A cache is dropped when its cluster goes: turned off, resized (AWS
 * replaces the cluster, and "All existing cached data is deleted"), or its stage or API deleted.
 */
final class StageResponseCache {

    /** The most entries one stage's cache holds; the least recently used goes first. */
    static final int MAX_ENTRIES_PER_STAGE = 1000;

    /** A cached integration response, each header with all its values, and when it expires, in epoch milliseconds. */
    record CachedResponse(int status, Object entity, Map<String, List<String>> headers, long expiresAt) { }

    /** A cache key parameter and the values the request gives it; null when it gives none. */
    record KeyParameter(String name, List<String> values) { }

    /** An entry's key within its stage's cache: the integration's cache namespace and its key parameters. */
    record Key(String namespace, List<KeyParameter> parameters) { }

    private final Map<StageScope, Map<Key, CachedResponse>> stages = new ConcurrentHashMap<>();

    /**
     * The entries of the stage's current cache. A request that took them before the cache was dropped stores
     * its response in the dropped map, which nothing reads again, so it cannot refill the new cache.
     */
    Map<Key, CachedResponse> entries(StageScope scope) {
        return stages.computeIfAbsent(scope, ignored -> BoundedMaps.leastRecentlyUsed(MAX_ENTRIES_PER_STAGE));
    }

    void drop(StageScope scope) {
        stages.remove(scope);
    }

    void dropApi(String accountId, String region, String apiId) {
        stages.keySet().removeIf(scope -> scope.accountId().equals(accountId) && scope.region().equals(region)
                && scope.apiId().equals(apiId));
    }

    void dropAccount(String accountId) {
        stages.keySet().removeIf(scope -> scope.accountId().equals(accountId));
    }

    void clear() {
        stages.clear();
    }
}
