package io.floci.aws.services.elasticache;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Reads the RDB files caches are seeded with from S3 as ElastiCache does: as the principal of the cache's Region,
 * {@code <region>.elasticache-snapshot.amazonaws.com}, where the policies of the bucket and of the KMS key the file is
 * encrypted with let it. With IAM enforcement off nothing is checked.
 */
@ApplicationScoped
class SnapshotSeedFiles {

    private static final String GET_OBJECT = "s3:GetObject";
    /** What the user guide's bucket policy grants on the bucket itself. */
    private static final List<String> BUCKET_ACTIONS = List.of("s3:GetBucketAcl", "s3:ListBucket");

    private final S3Service s3;
    private final KmsService kms;
    private final ServiceCallAuthorizer serviceCalls;
    private final IamConditionContextResolver conditions;
    private final RegionResolver regions;

    @Inject
    SnapshotSeedFiles(S3Service s3, KmsService kms, ServiceCallAuthorizer serviceCalls,
                      IamConditionContextResolver conditions, RegionResolver regions) {
        this.s3 = s3;
        this.kms = kms;
        this.serviceCalls = Objects.requireNonNull(serviceCalls);
        this.conditions = conditions;
        this.regions = regions;
    }

    /**
     * The content of the object {@code key} of {@code bucket}, for a cache in {@code region}.
     *
     * @throws AwsException S3's {@code NoSuchBucket}, its {@code AccessDenied} where a policy does not let ElastiCache
     *                      read the file, whether there is one or not, or its {@code NoSuchKey}
     */
    byte[] read(String bucket, String key, String region) {
        String principal = region + ".elasticache-snapshot";
        String partition = s3.bucketPartition(bucket);
        String bucketArn = S3ResourceArns.bucket(partition, bucket);
        String objectArn = S3ResourceArns.object(partition, bucket, key);
        if (s3.findBucketRegion(bucket).isPresent()
                && !BUCKET_ACTIONS.stream().allMatch(action -> allows(principal, action, bucketArn, Map.of()))) {
            throw S3Service.accessDeniedException(bucket, key);
        }
        try (S3Service.ObjectRead read = s3.openObjectForService(bucket, key, null,
                object -> mayRead(principal, objectArn, object) && mayDecrypt(principal, partition, object))) {
            return read.body().readAllBytes();
        } catch (AwsException e) {
            if ("NoSuchKey".equals(e.getErrorCode()) && !allows(principal, GET_OBJECT, objectArn, Map.of())) {
                throw S3Service.accessDeniedException(bucket, key);
            }
            throw e;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read s3://" + bucket + "/" + key, e);
        }
    }

    private boolean mayRead(String principal, String objectArn, S3Object object) {
        Map<String, List<String>> tags =
                IamConditionContextResolver.existingObjectTags(GET_OBJECT, object.getTags());
        return allows(principal, GET_OBJECT, objectArn, tags == null ? Map.of() : tags);
    }

    /** Whether the policy of the key {@code object} is encrypted with, if any, lets the service have it decrypted. */
    private boolean mayDecrypt(String principal, String partition, S3Object object) {
        S3Service.NamedKmsKey key = s3.objectKmsKey(object);
        if (key == null) {
            return true;
        }
        String keyArn = kms.findKeyArnOfAccount(key.name(), key.account(), key.region()).orElse(key.name());
        return IamAuthorizedActions.forwarded(GET_OBJECT).stream().allMatch(use -> allows(principal, use.action(),
                keyArn, conditions.forwardedConditions(use, keyArn, key.region(), partition, regions.getAccountId(),
                        s3.forwardedKmsRequest(use.context(), key))));
    }

    private boolean allows(String principal, String action, String resourceArn, Map<String, List<String>> keys) {
        return serviceCalls.authorize(principal, action, resourceArn, null, null, keys) == Decision.ALLOW;
    }
}
