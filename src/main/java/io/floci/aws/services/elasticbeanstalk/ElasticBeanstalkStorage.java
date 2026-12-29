package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.s3.S3ObjectActions;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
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
    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    ElasticBeanstalkStorage(S3Service s3Service, LifecycleServiceRole serviceRole, RegionResolver regionResolver,
                            IamEnforcementFilter enforcement, IamConditionContextResolver conditions,
                            RoleResourceAccessAuthorizer roleAccess) {
        this.s3Service = s3Service;
        this.serviceRole = serviceRole;
        this.regionResolver = regionResolver;
        this.enforcement = enforcement;
        this.conditions = conditions;
        this.roleAccess = roleAccess;
    }

    /**
     * Requires that the signer of the request may read the source bundle of the version it creates, which AWS asks S3
     * for with HeadObject. One that is not there is taken.
     *
     * @throws AwsException {@code InvalidParameterCombination} when the bundle may not be read
     */
    void requireReadable(String bucket, String key) {
        if (bucket == null || key == null) {
            return;
        }
        try {
            requireMay("HeadObject", bucket, key);
        } catch (AwsException e) {
            throw "AccessDenied".equals(e.getErrorCode()) ? unreadable(bucket, key) : e;
        }
    }

    /**
     * As the method above, for {@code creator}, the identity a CloudFormation stack in {@code region} acts as.
     *
     * @throws AwsException {@code InvalidParameterCombination} when the bundle may not be read
     */
    void requireReadable(Caller creator, String bucket, String key, String region) {
        if (bucket == null || key == null || !enforcement.enforces()) {
            return;
        }
        String action = S3ObjectActions.forOperation("HeadObject");
        String object = object(bucket, key);
        if (!(creator instanceof Caller.Session session) || session.policies() == null || session.session() == null
                || roleAccess.sessionRefusal(session.policies(), session.session(), action, object, region,
                        conditions.withResourceContext(asBeanstalk(action, object), action, object), null)
                        .isPresent()) {
            throw unreadable(bucket, key);
        }
    }

    private static AwsException unreadable(String bucket, String key) {
        return new AwsException("InvalidParameterCombination", "Unable to download from S3 location (Bucket: " + bucket
                + "  Key: " + key + "). Reason: Forbidden: S3Bucket=" + bucket + ", S3Key=" + key, 400);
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
        String object = object(bucket, key);
        enforcement.authorizeDelegatedResource(action, object, asBeanstalk(action, object));
    }

    private String object(String bucket, String key) {
        return S3ResourceArns.object(s3Service.bucketPartition(bucket), bucket, key);
    }

    /** The condition keys of {@code action} on {@code object} that Elastic Beanstalk calls for its caller. */
    private Map<String, List<String>> asBeanstalk(String action, String object) {
        return IamEnforcementFilter.withForwardedCall(conditions.objectVersionConditions(action, object, null),
                ELASTIC_BEANSTALK);
    }

    private boolean ownsBucket(String bucket) {
        return s3Service.bucketExists(bucket)
                && regionResolver.getAccountId().equals(s3Service.getBucketOwnerAccountId(bucket));
    }
}
