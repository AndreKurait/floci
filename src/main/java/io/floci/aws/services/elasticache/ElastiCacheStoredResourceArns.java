package io.floci.aws.services.elasticache;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks ElastiCache of the resources a request names: the tags it keeps on a user, a user group, a replication
 * group, a cache cluster, a snapshot, a subnet group, a parameter group or a serverless cache, which the
 * request-resources table's resource-tag keys for those types take as their values ({@code aws:ResourceTag/<key>}).
 */
@ApplicationScoped
public class ElastiCacheStoredResourceArns implements StoredResourceArns {

    private final ElastiCacheService elastiCache;
    private final ElastiCacheServerlessService serverless;

    @Inject
    public ElastiCacheStoredResourceArns(ElastiCacheService elastiCache, ElastiCacheServerlessService serverless) {
        this.elastiCache = elastiCache;
        this.serverless = serverless;
    }

    @Override
    public String namespace() {
        return "elasticache";
    }

    /** A request names an ElastiCache resource by the name or ID its ARN ends in: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> namedAlike() {
        return Map.of("SnapshottingClusterId", "CacheClusterId", "UserGroupIdsToRemove", "UserGroupIdsToAdd");
    }

    /** Whether the caller holds the resource; unknown for an ARN ElastiCache finds nothing under. */
    @Override
    public Optional<Boolean> holds(String arn) {
        return storedResourceTags(arn).isPresent() || elastiCache.holdsMemberCluster(arn) ? Optional.of(true)
                : Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return storedResourceTags(arn).map(StoredResourceArns::withEmptyValues).orElse(Map.of());
    }

    private Optional<Map<String, String>> storedResourceTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "elasticache")) {
            return Optional.empty();
        }
        return AwsArnUtils.parse(arn).resource().startsWith(ElastiCacheResourceType.SERVERLESS_CACHE.prefix())
                ? serverless.storedResourceTags(arn) : elastiCache.storedResourceTags(arn);
    }
}
