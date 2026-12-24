package io.floci.aws.services.cloudtrail;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.cloudtrail.model.Trail;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.ServiceWriter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Writes a trail's log files to its S3 bucket as CloudTrail does: as {@code cloudtrail.amazonaws.com}, for the trail,
 * where the bucket's policy lets it, with the {@code bucket-owner-full-control} ACL the policy may ask for, and
 * encrypted with the trail's AWS KMS key where it has one, which the key's policy has to let it use. With IAM
 * enforcement off neither policy is checked.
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
    private static final String KEY_ENCRYPTION = "aws:kms";
    /** The encryption context of a trail's log files, beside the one S3 adds. */
    private static final String TRAIL_CONTEXT = "aws:cloudtrail:arn";

    private final ServiceCallAuthorizer serviceCalls;
    private final S3Service s3;
    private final KmsService kms;

    @Inject
    public TrailBucketAccess(ServiceCallAuthorizer serviceCalls, S3Service s3, KmsService kms) {
        this.serviceCalls = serviceCalls;
        this.s3 = s3;
        this.kms = kms;
    }

    /** The folder of {@code trail}'s log files, for the events of {@code accountId}, with its closing slash. */
    static String folder(Trail trail, String accountId) {
        String prefix = trail.s3KeyPrefix() == null || trail.s3KeyPrefix().isEmpty()
                ? "" : trail.s3KeyPrefix() + (trail.s3KeyPrefix().endsWith("/") ? "" : "/");
        return prefix + "AWSLogs/" + accountId + "/CloudTrail/";
    }

    /**
     * Refuses {@code trail} when its bucket's policy does not let CloudTrail read the bucket's ACL and write under the
     * trail's folder, the two things the bucket policy AWS documents grants, when there is no such bucket, or when its
     * log files could not be encrypted with its key.
     */
    void requireDeliverable(Trail trail) {
        String bucket = trail.s3BucketName();
        if (!mayUse(trail, "s3:GetBucketAcl", S3ResourceArns.bucket(s3.bucketPartition(bucket), bucket), Map.of())
                || !mayWrite(trail, folder(trail, accountId(trail)))) {
            throw s3.findBucketRegion(bucket).isEmpty()
                    ? new AwsException("S3BucketDoesNotExistException", "S3 bucket " + bucket + " does not exist!", 400)
                    : new AwsException("InsufficientS3BucketPolicyException",
                            "Incorrect S3 bucket policy is detected for bucket: " + bucket, 400);
        }
        if (trail.kmsKeyId() != null && serviceCalls.enforcementEnabled()) {
            requireKey(trail);
        }
    }

    /**
     * Asks AWS KMS for what CloudTrail needs of the key of {@code trail}: a data key as S3 asks for it with each log
     * file, which CloudTrail asks for "to verify that the KMS key exists and that CloudTrail has permission to use it
     * for encryption" (CloudTrail user guide, "How AWS CloudTrail uses AWS KMS"). "If you are using an existing S3
     * bucket with an S3 Bucket Key, kms:Decrypt permissions are required to create or update a trail" ("Configure AWS
     * KMS key policies for CloudTrail"). That page also has a statement for kms:DescribeKey, but a trail whose key's
     * policy lacks it is created.
     */
    private void requireKey(Trail trail) {
        String bucket = trail.s3BucketName();
        String key = trail.kmsKeyId();
        if (findKeyArn(trail).isEmpty()) {
            throw new AwsException("KmsKeyNotFoundException",
                    "KMS key " + key + " does not exist in the Region of S3 bucket " + bucket, 400);
        }
        PutObjectOptions options = options(trail);
        if (!s3.usesBucketKey(bucket, options) || mayUse(trail, "kms:Decrypt", key,
                Map.of("kms:EncryptionContext:" + TRAIL_CONTEXT, List.of(trail.trailArn())))) {
            try {
                s3.requireDataKey(bucket, folder(trail, accountId(trail)), options);
                return;
            } catch (AwsException refused) {
                if (!"AccessDenied".equals(refused.getErrorCode())) {
                    throw new AwsException("KmsException", refused.getMessage(), 400);
                }
            }
        }
        throw new AwsException("InsufficientEncryptionPolicyException",
                "Insufficient permissions to access S3 bucket " + bucket + " or KMS key " + key, 400);
    }

    /**
     * The ARN of the key {@code trail} names, an id or alias name in the trail's account: "The KMS key that you choose
     * must be in the same Region as the S3 bucket" (CloudTrail user guide, "Encrypting CloudTrail log files"). Empty
     * for a trail without a key, and where AWS KMS holds no such key there.
     */
    Optional<String> findKeyArn(Trail trail) {
        return s3.findBucketRegion(trail.s3BucketName()).flatMap(region ->
                kms.findKeyArnOfAccount(trail.kmsKeyId(), accountId(trail), region)
                        .filter(arn -> region.equals(AwsArnUtils.parse(arn).region())));
    }

    /**
     * Writes a log file, which S3 refuses with {@code AccessDenied} where the bucket's policy or that of the trail's
     * key does not allow it.
     */
    void write(Trail stored, String key, byte[] logFile) {
        // A trail stored before its key was kept by ARN.
        Trail trail = findKeyArn(stored).map(stored::withKmsKeyId).orElse(stored);
        String bucket = trail.s3BucketName();
        if (!mayWrite(trail, key)) {
            throw s3.findBucketRegion(bucket).isEmpty()
                    ? new AwsException("NoSuchBucket", "The specified bucket does not exist", 404)
                    : new AwsException("AccessDenied", ServicePrincipals.of(SERVICE)
                            + " is not authorized to perform: s3:PutObject on resource: "
                            + S3ResourceArns.object(s3.bucketPartition(bucket), bucket, key), 403);
        }
        s3.putObject(bucket, key, logFile, "application/x-gzip", Map.of(), options(trail));
    }

    /** What CloudTrail sends S3 with each log file of {@code trail}. */
    private static PutObjectOptions options(Trail trail) {
        PutObjectOptions options = new PutObjectOptions().withAcl(OWNER_ACL);
        if (trail.kmsKeyId() == null) {
            return options.withServerSideEncryption(ENCRYPTION);
        }
        return options.withServerSideEncryption(KEY_ENCRYPTION).withSseKmsKeyId(trail.kmsKeyId())
                .withSseKmsEncryptionContext(Map.of(TRAIL_CONTEXT, trail.trailArn()))
                .withServiceWriter(new ServiceWriter(SERVICE, trail.trailArn(), accountId(trail)));
    }

    private boolean mayWrite(Trail trail, String key) {
        String bucket = trail.s3BucketName();
        PutObjectOptions options = options(trail);
        Map<String, List<String>> requestKeys = new HashMap<>();
        requestKeys.put("s3:x-amz-acl", List.of(options.getAcl()));
        requestKeys.put("s3:x-amz-server-side-encryption", List.of(options.getServerSideEncryption()));
        if (options.getSseKmsKeyId() != null) {
            requestKeys.put("s3:x-amz-server-side-encryption-aws-kms-key-id", List.of(options.getSseKmsKeyId()));
        }
        return mayUse(trail, "s3:PutObject", S3ResourceArns.object(s3.bucketPartition(bucket), bucket, key),
                requestKeys);
    }

    private boolean mayUse(Trail trail, String action, String resourceArn, Map<String, List<String>> requestKeys) {
        return serviceCalls.authorize(SERVICE, action, resourceArn, trail.trailArn(), accountId(trail), requestKeys)
                == Decision.ALLOW;
    }

    private static String accountId(Trail trail) {
        return AwsArnUtils.parse(trail.trailArn()).accountId();
    }
}
