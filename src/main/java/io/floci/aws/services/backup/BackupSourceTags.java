package io.floci.aws.services.backup;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ReservedTagKeys;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.StoredResourceArnsByNamespace;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.Map;
import java.util.TreeMap;

/**
 * The tags of a resource AWS Backup backs up, which its recovery point gets too: "AWS Backup copies tags from the
 * resources it helps protect to your recovery points" (AWS Backup developer guide, Copying tags onto backups).
 */
@ApplicationScoped
public class BackupSourceTags {

    private final StoredResourceArnsByNamespace stored;
    private final S3Service s3;
    private final RegionResolver regionResolver;

    @Inject
    public BackupSourceTags(Instance<StoredResourceArns> stored, S3Service s3, RegionResolver regionResolver) {
        this.stored = new StoredResourceArnsByNamespace(stored);
        this.s3 = s3;
        this.regionResolver = regionResolver;
    }

    /**
     * The tags {@code resourceArn}'s resource has, by key; none for a resource Floci does not hold or one of another
     * account or Region than the current one, which AWS Backup does not back up. A key AWS reserves is its own service's
     * and stays with the resource.
     */
    Map<String, String> of(String resourceArn) {
        Map<String, String> tags = new TreeMap<>();
        if (AwsArnUtils.isArn(resourceArn)) {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
            if (isCurrent(arn.accountId(), regionResolver.getAccountId())
                    && isCurrent(arn.region(), regionResolver.getRegion())) {
                if ("s3".equals(arn.service())) {
                    tags.putAll(bucketTags(arn.resource()));
                } else {
                    stored.of(arn.service()).forEach(reader -> tags.putAll(reader.storedTags(resourceArn)));
                }
            }
        }
        tags.keySet().removeIf(ReservedTagKeys::isReserved);
        return tags;
    }

    /** A bucket's tags as GetBucketTagging answers them: IAM reads them only where the bucket has ABAC turned on. */
    private Map<String, String> bucketTags(String bucket) {
        try {
            return StoredResourceArns.withEmptyValues(s3.getBucketTagging(bucket));
        } catch (AwsException expected) {
            // The account has no such bucket.
            return Map.of();
        }
    }

    private static boolean isCurrent(String named, String current) {
        return named.isEmpty() || named.equals(current);
    }
}
