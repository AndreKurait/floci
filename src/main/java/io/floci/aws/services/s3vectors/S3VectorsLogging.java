package io.floci.aws.services.s3vectors;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3vectors.model.VectorBucketLogging;
import io.floci.aws.services.secretsmanager.ManagedSecretCallerAccess;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Sets the server access logging of a vector bucket, after the checks PutVectorBucketLogging makes of the target
 * bucket with the caller's permissions. {@link S3VectorsAccessLogs} delivers the logs.
 */
@ApplicationScoped
public class S3VectorsLogging {


    private final S3VectorsService vectors;
    private final S3VectorsAccessLogs accessLogs;
    private final S3Service s3;
    private final ManagedSecretCallerAccess callerAccess;

    @Inject
    public S3VectorsLogging(S3VectorsService vectors, S3VectorsAccessLogs accessLogs, S3Service s3,
                            ManagedSecretCallerAccess callerAccess) {
        this.vectors = vectors;
        this.accessLogs = accessLogs;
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
            requireMayRead(caller, logging.targetBucket(), region);
        }
        accessLogs.putLogging(bucketName, logging, region);
    }

    /**
     * The caller's own permissions on the target bucket, which S3 Vectors checks the target with: the actions the
     * generated table gives PutVectorBucketLogging ({@link IamAuthorizedActions#callerRequests}).
     */
    private void requireMayRead(Caller caller, String target, String region) {
        try {
            callerAccess.requireMayReadBucket(caller, "s3vectors", IamAuthorizedActions
                            .callerRequests("s3vectors", "PutVectorBucketLogging").stream()
                            .map(IamAuthorizedActions.RunRequest::action).toList(),
                    S3ResourceArns.bucket(s3.bucketPartition(target), target), region);
        } catch (AwsException e) {
            throw "AccessDenied".equals(e.getErrorCode())
                    ? new AwsException("AccessDeniedException", e.getMessage(), 403) : e;
        }
    }
}
