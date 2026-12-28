package io.floci.aws.services.cur;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.cur.model.ReportDefinition;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Asks the policy of an S3 bucket whether a billing report may be delivered there. For a Cost and Usage Report it has
 * to let {@code billingreports.amazonaws.com} read the bucket's ACL and policy and write the report, as the policy does
 * that the user guide gives under "Setting up an Amazon S3 bucket for Cost and Usage Reports"; for a data export it has
 * to let {@code bcm-data-exports.amazonaws.com} write, as the one under "Setting up an Amazon S3 bucket for data
 * exports" does. With IAM enforcement off every bucket is accepted.
 */
@ApplicationScoped
public class ReportBucketAccess {

    /** What Data Exports writes at the bucket's root when an export is made or changed, to see that it may write. */
    private static final String EXPORT_TEST_KEY = "aws-programmatic-access-test-object";
    private static final String GET_BUCKET_ACL = IamAuthorizedActions.actionFor("s3", "GetBucketAcl");
    private static final String GET_BUCKET_POLICY = IamAuthorizedActions.actionFor("s3", "GetBucketPolicy");
    private static final String PUT_OBJECT = IamAuthorizedActions.actionFor("s3", "PutObject");

    private final ServiceCallAuthorizer serviceCalls;
    private final S3Service s3;

    @Inject
    public ReportBucketAccess(ServiceCallAuthorizer serviceCalls, S3Service s3) {
        this.serviceCalls = serviceCalls;
        this.s3 = s3;
    }

    /**
     * Refuses {@code report}, of the account {@code accountId}, when its bucket's policy does not let a run of it be
     * written, or when there is no such bucket.
     */
    void requireDeliverable(ReportDefinition report, String accountId) {
        String key = ParquetEmitter.objectKey(report.getS3Prefix(), report.getReportName(),
                UUID.randomUUID().toString());
        String bucket = report.getS3Bucket();
        String partition = s3.bucketPartition(bucket);
        String bucketArn = S3ResourceArns.bucket(partition, bucket);
        ParquetEmitter.Delivery delivery = ParquetEmitter.Delivery.report(report.getS3Region(), accountId);
        if (!mayUse(delivery, accountId, bucket, GET_BUCKET_ACL, bucketArn)
                || !mayUse(delivery, accountId, bucket, GET_BUCKET_POLICY, bucketArn)
                || !mayUse(delivery, accountId, bucket, PUT_OBJECT, S3ResourceArns.object(partition, bucket, key))) {
            throw new AwsException("ValidationException", "Failed to verify customer bucket permission. accountId= "
                    + accountId + ", bucket name: " + bucket + ", bucket region: " + report.getS3Region(), 400);
        }
    }

    /**
     * Refuses the export {@code exportArn} of the account {@code accountId} when the policy of {@code bucket} does not
     * let it be written there, or when there is no such bucket.
     */
    public void requireExportDeliverable(String exportArn, String accountId, String bucket) {
        String testObject = S3ResourceArns.object(s3.bucketPartition(bucket), bucket, EXPORT_TEST_KEY);
        if (!mayUse(ParquetEmitter.Delivery.export(exportArn), accountId, bucket, PUT_OBJECT, testObject)) {
            throw new AwsException("ValidationException", "S3 bucket permission validation failed", 400);
        }
    }

    // An S3 ARN names no Region, so the policy's aws:RequestedRegion is that of the bucket, where the call is made.
    private boolean mayUse(ParquetEmitter.Delivery delivery, String accountId, String bucket, String action,
                           String resourceArn) {
        Map<String, List<String>> calledInBucketRegion = IamConditionContextResolver.regionCalledContext(
                s3.findBucketRegion(bucket).orElse(null));
        return serviceCalls.authorize(delivery.service(), action, resourceArn, delivery.sourceArn(), accountId,
                calledInBucketRegion) == Decision.ALLOW;
    }
}
