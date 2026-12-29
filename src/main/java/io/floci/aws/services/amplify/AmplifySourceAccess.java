package io.floci.aws.services.amplify;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.ServiceReaderKeyAccess;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Whether Amplify may read the bucket a branch is deployed from: it does so as {@code amplify.amazonaws.com}, so "you
 * must create your own bucket policy that grants Amplify Hosting permission to retrieve the objects in your S3 bucket"
 * (user guide, "Creating a bucket policy to deploy a static website from S3 using the AWS SDKs"), and the policy of
 * the KMS key of an encrypted file has to let it decrypt the file. With IAM enforcement off everything is allowed.
 */
@ApplicationScoped
class AmplifySourceAccess {

    private static final String AMPLIFY = "amplify";
    private static final String GET_OBJECT = "s3:GetObject";
    private static final String LIST_BUCKET = "s3:ListBucket";
    private static final String PREFIX = "s3:prefix";

    private final S3Service s3;
    private final ServiceReaderKeyAccess keys;
    private final ServiceCallAuthorizer serviceCalls;
    private final RegionResolver regions;

    @Inject
    AmplifySourceAccess(S3Service s3, ServiceReaderKeyAccess keys, ServiceCallAuthorizer serviceCalls,
                        RegionResolver regions) {
        this.s3 = s3;
        this.keys = Objects.requireNonNull(keys);
        this.serviceCalls = Objects.requireNonNull(serviceCalls);
        this.regions = regions;
    }

    /** Whether Amplify may read {@code object} for the branch {@code branchArn}. */
    boolean mayRead(S3Object object, String branchArn) {
        Map<String, List<String>> tags =
                IamConditionContextResolver.existingObjectTags(GET_OBJECT, object.getTags());
        return allows(GET_OBJECT, objectArn(object.getBucketName(), object.getKey()), branchArn,
                tags == null ? Map.of() : tags)
                && keys.mayDecrypt(object, AMPLIFY, sourceArn(branchArn), regions.getAccountId());
    }

    /**
     * Whether S3 tells Amplify that {@code bucket} has no object {@code key}: only a reader that may also list the
     * bucket is told, every other is refused as for an object it may not read (S3 API reference, GetObject).
     */
    boolean mayTellMissing(String bucket, String key, String branchArn) {
        return allows(GET_OBJECT, objectArn(bucket, key), branchArn, Map.of())
                && allows(LIST_BUCKET, bucketArn(bucket), branchArn, Map.of());
    }

    /** Whether Amplify may list what {@code bucket} has under {@code prefix} for the branch {@code branchArn}. */
    boolean mayList(String bucket, String prefix, String branchArn) {
        return allows(LIST_BUCKET, bucketArn(bucket), branchArn, Map.of(PREFIX, List.of(prefix)));
    }

    /** The refusal AWS's emulator evaluation suite recorded of a bucket whose policy does not let Amplify read it. */
    static AwsException refusal() {
        return new AwsException("UnauthorizedException",
                "The bucket policy is either missing or has insufficient permissions for this operation", 401);
    }

    private boolean allows(String action, String resourceArn, String branchArn, Map<String, List<String>> keys) {
        return serviceCalls.authorize(AMPLIFY, action, resourceArn, sourceArn(branchArn), regions.getAccountId(), keys)
                == Decision.ALLOW;
    }

    /** User guide: "In your bucket policy, the aws:SourceArn must be a URL-encoded (percent-encoding) branch ARN." */
    private static String sourceArn(String branchArn) {
        return SigV4Canonicalization.uriEncode(branchArn);
    }

    private String bucketArn(String bucket) {
        return S3ResourceArns.bucket(s3.bucketPartition(bucket), bucket);
    }

    private String objectArn(String bucket, String key) {
        return S3ResourceArns.object(s3.bucketPartition(bucket), bucket, key);
    }
}
