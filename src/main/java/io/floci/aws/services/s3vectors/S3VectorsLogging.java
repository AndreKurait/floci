package io.floci.aws.services.s3vectors;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3vectors.model.VectorBucketLogging;
import io.floci.aws.services.secretsmanager.ManagedSecretCallerAccess;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/**
 * Sets the server access logging of a vector bucket, after the checks PutVectorBucketLogging makes of the target
 * bucket with the caller's permissions. The configuration is stored and returned; no log is delivered.
 */
@ApplicationScoped
public class S3VectorsLogging {

    /** What the API reference asks of the caller on the target bucket. */
    private static final List<String> TARGET_ACTIONS = List.of("s3:ListBucket", "s3:GetBucketLocation",
            "s3:GetEncryptionConfiguration", "s3:GetBucketObjectLockConfiguration");

    private final S3VectorsService vectors;
    private final S3Service s3;
    private final ManagedSecretCallerAccess callerAccess;

    @Inject
    public S3VectorsLogging(S3VectorsService vectors, S3Service s3, ManagedSecretCallerAccess callerAccess) {
        this.vectors = vectors;
        this.s3 = s3;
        this.callerAccess = callerAccess;
    }

    /**
     * Has the vector bucket log as {@code logging} says, null to turn it off.
     *
     * @param caller who sets it: the signer of the request, or the identity a CloudFormation stack acts as
     */
    public void put(Caller caller, String bucketName, VectorBucketLogging logging, String region) {
        vectors.getVectorBucket(bucketName, region);
        if (logging != null) {
            requireUsable(caller, logging.targetBucket(), region);
        }
        vectors.setLogging(bucketName, logging, region);
    }

    private void requireUsable(Caller caller, String target, String region) {
        try {
            callerAccess.requireMayReadBucket(caller, "s3vectors", TARGET_ACTIONS,
                    S3ResourceArns.bucket(s3.bucketPartition(target), target), region);
        } catch (AwsException e) {
            throw "AccessDenied".equals(e.getErrorCode())
                    ? new AwsException("AccessDeniedException", e.getMessage(), 403) : e;
        }
        if (!s3.ownsBucket(target)) {
            throw refused(target, "must exist and be owned by the account of the vector bucket");
        }
        if (!region.equals(s3.findBucketRegion(target).orElse(null))) {
            throw refused(target, "must be in the same AWS Region as the vector bucket");
        }
        if (s3.defaultEncryptionAlgorithm(target).orElse("").startsWith("aws:kms")) {
            throw refused(target, "must not use SSE-KMS or DSSE-KMS default encryption");
        }
        if (s3.isObjectLockEnabled(target)) {
            throw refused(target, "must not have S3 Object Lock enabled");
        }
    }

    private static AwsException refused(String target, String requirement) {
        return new AwsException("ValidationException", "The target bucket " + target + " " + requirement + ".", 400);
    }
}
