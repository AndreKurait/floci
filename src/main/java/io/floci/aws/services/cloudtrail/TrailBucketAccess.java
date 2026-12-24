package io.floci.aws.services.cloudtrail;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.cloudtrail.model.Trail;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

/**
 * Writes a trail's log files to its S3 bucket as CloudTrail does: as {@code cloudtrail.amazonaws.com}, for the trail,
 * where the bucket's policy lets it, with the {@code bucket-owner-full-control} ACL the policy may ask for. With IAM
 * enforcement off nothing is checked.
 */
@ApplicationScoped
public class TrailBucketAccess {

    private static final String SERVICE = "cloudtrail";
    private static final String OWNER_ACL = "bucket-owner-full-control";
    /**
     * "If you don't enable SSE-KMS encryption, your log files and digest files are encrypted using SSE-S3 encryption"
     * (CloudTrail user guide, "Encrypting CloudTrail log files"), whatever the bucket encrypts with by default.
     */
    private static final String ENCRYPTION = "AES256";

    private final ServiceCallAuthorizer serviceCalls;
    private final S3Service s3;

    @Inject
    public TrailBucketAccess(ServiceCallAuthorizer serviceCalls, S3Service s3) {
        this.serviceCalls = serviceCalls;
        this.s3 = s3;
    }

    /** The folder of {@code trail}'s log files, for the events of {@code accountId}, with its closing slash. */
    static String folder(Trail trail, String accountId) {
        String prefix = trail.s3KeyPrefix() == null || trail.s3KeyPrefix().isEmpty()
                ? "" : trail.s3KeyPrefix() + (trail.s3KeyPrefix().endsWith("/") ? "" : "/");
        return prefix + "AWSLogs/" + accountId + "/CloudTrail/";
    }

    /**
     * Refuses {@code trail} when its bucket's policy does not let CloudTrail read the bucket's ACL and write under the
     * trail's folder, the two things the bucket policy AWS documents grants, or when there is no such bucket.
     */
    void requireDeliverable(Trail trail) {
        String bucket = trail.s3BucketName();
        if (mayUse(trail, "s3:GetBucketAcl", S3ResourceArns.bucket(s3.bucketPartition(bucket), bucket), Map.of())
                && mayWrite(trail, folder(trail, accountId(trail)))) {
            return;
        }
        throw s3.findBucketRegion(bucket).isEmpty()
                ? new AwsException("S3BucketDoesNotExistException", "S3 bucket " + bucket + " does not exist!", 400)
                : new AwsException("InsufficientS3BucketPolicyException",
                        "Incorrect S3 bucket policy is detected for bucket: " + bucket, 400);
    }

    /** Writes a log file, which S3 refuses with {@code AccessDenied} where the bucket's policy does not allow it. */
    void write(Trail trail, String key, byte[] logFile) {
        String bucket = trail.s3BucketName();
        if (!mayWrite(trail, key)) {
            throw s3.findBucketRegion(bucket).isEmpty()
                    ? new AwsException("NoSuchBucket", "The specified bucket does not exist", 404)
                    : new AwsException("AccessDenied", ServicePrincipals.of(SERVICE)
                            + " is not authorized to perform: s3:PutObject on resource: "
                            + S3ResourceArns.object(s3.bucketPartition(bucket), bucket, key), 403);
        }
        s3.putObject(bucket, key, logFile, "application/x-gzip", Map.of(),
                new PutObjectOptions().withAcl(OWNER_ACL).withServerSideEncryption(ENCRYPTION));
    }

    private boolean mayWrite(Trail trail, String key) {
        String bucket = trail.s3BucketName();
        return mayUse(trail, "s3:PutObject", S3ResourceArns.object(s3.bucketPartition(bucket), bucket, key),
                Map.of("s3:x-amz-acl", List.of(OWNER_ACL), "s3:x-amz-server-side-encryption", List.of(ENCRYPTION)));
    }

    private boolean mayUse(Trail trail, String action, String resourceArn, Map<String, List<String>> requestKeys) {
        return serviceCalls.authorize(SERVICE, action, resourceArn, trail.trailArn(), accountId(trail), requestKeys)
                == Decision.ALLOW;
    }

    private static String accountId(Trail trail) {
        return AwsArnUtils.parse(trail.trailArn()).accountId();
    }
}
