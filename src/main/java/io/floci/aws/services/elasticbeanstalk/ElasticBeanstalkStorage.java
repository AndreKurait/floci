package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.s3.S3ObjectActions;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Optional;

/** What Elastic Beanstalk keeps in the account's S3 buckets. */
@ApplicationScoped
class ElasticBeanstalkStorage {

    private static final Logger LOG = Logger.getLogger(ElasticBeanstalkStorage.class);

    private static final String ELASTIC_BEANSTALK = ServicePrincipals.of("elasticbeanstalk");

    private final S3Service s3Service;
    private final LifecycleServiceRole serviceRole;
    private final RegionResolver regionResolver;
    private final IamEnforcementFilter enforcement;
    private final IamConditionContextResolver conditions;

    @Inject
    ElasticBeanstalkStorage(S3Service s3Service, LifecycleServiceRole serviceRole, RegionResolver regionResolver,
                            IamEnforcementFilter enforcement, IamConditionContextResolver conditions) {
        this.s3Service = s3Service;
        this.serviceRole = serviceRole;
        this.regionResolver = regionResolver;
        this.enforcement = enforcement;
        this.conditions = conditions;
    }

    /**
     * The account's bucket for the Region, created when it is not there. Its ACLs are enabled, as AWS documents
     * (https://docs.aws.amazon.com/elasticbeanstalk/latest/dg/AWSHowTo.S3.html).
     */
    synchronized String createStorageLocation(String region) {
        String bucket = "elasticbeanstalk-" + region + "-" + regionResolver.getAccountId();
        if (!ownsBucket(bucket)) {
            s3Service.createBucket(bucket, region, "ObjectWriter", null, null, null, null, null, null);
        }
        return bucket;
    }

    /** Deletes a version's source bundle as the application's service role; one that cannot be deleted stays. */
    void deleteSourceBundle(String roleArn, String bucket, String key) {
        try {
            if (!s3Service.bucketExists(bucket)) {
                LOG.warnv("The source bundle {0}/{1} is in no bucket", bucket, key);
                return;
            }
            Optional<String> refusal = serviceRole.refusal(roleArn, "s3", "DeleteObject",
                    S3ResourceArns.object(s3Service.bucketPartition(bucket), bucket, key),
                    s3Service.findBucketRegion(bucket).orElseGet(regionResolver::getRegion));
            if (refusal.isPresent()) {
                LOG.warnv("The source bundle {0}/{1} stays: {2}", bucket, key, refusal.get());
                return;
            }
            s3Service.deleteObject(bucket, key);
        } catch (AwsException e) {
            LOG.warnv(e, "Could not delete the source bundle {0}/{1}", bucket, key);
        }
    }

    /**
     * Deletes the source bundle of a version that is deleted, for the signer of the request. AWS asks S3 for the object
     * first: its error for one that is not there ends in S3's answer to HeadObject, and DeleteObject gives none.
     *
     * @throws AwsException {@code SourceBundleDeletionFailure} when the bundle is not there or may not be deleted
     */
    void deleteSourceBundle(String bucket, String key) {
        try {
            requireMay("HeadObject", bucket, key);
            if (!s3Service.bucketExists(bucket) || !s3Service.objectExists(bucket, key)) {
                throw new AwsException("NotFound", "Not Found", 404);
            }
            requireMay("DeleteObject", bucket, key);
            s3Service.deleteObject(bucket, key);
        } catch (AwsException e) {
            throw new AwsException("SourceBundleDeletionFailure",
                    "Application version deleted but unable to delete S3 source bundle: " + e.getMessage(), 400);
        }
    }

    private void requireMay(String operation, String bucket, String key) {
        if (!enforcement.enforces()) {
            return;
        }
        String action = S3ObjectActions.forOperation(operation);
        String object = S3ResourceArns.object(s3Service.bucketPartition(bucket), bucket, key);
        enforcement.authorizeDelegatedResource(action, object, IamEnforcementFilter.withForwardedCall(
                conditions.objectVersionConditions(action, object, null), ELASTIC_BEANSTALK));
    }

    private boolean ownsBucket(String bucket) {
        return s3Service.bucketExists(bucket)
                && regionResolver.getAccountId().equals(s3Service.getBucketOwnerAccountId(bucket));
    }
}
