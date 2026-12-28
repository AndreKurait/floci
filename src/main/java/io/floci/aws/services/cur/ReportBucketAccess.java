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
 * Asks the policy of a Cost and Usage Report's S3 bucket whether the report may be delivered there: it has to let
 * {@code billingreports.amazonaws.com} read the bucket's ACL and policy and write the report, as the policy does that
 * the user guide gives under "Setting up an Amazon S3 bucket for Cost and Usage Reports". With IAM enforcement off
 * every bucket is accepted.
 */
@ApplicationScoped
public class ReportBucketAccess {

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
        if (!mayUse(report, accountId, GET_BUCKET_ACL, bucketArn)
                || !mayUse(report, accountId, GET_BUCKET_POLICY, bucketArn)
                || !mayUse(report, accountId, PUT_OBJECT, S3ResourceArns.object(partition, bucket, key))) {
            throw new AwsException("ValidationException", "Failed to verify customer bucket permission. accountId= "
                    + accountId + ", bucket name: " + bucket + ", bucket region: " + report.getS3Region(), 400);
        }
    }

    // An S3 ARN names no Region, so the policy's aws:RequestedRegion is that of the bucket, where the call is made.
    private boolean mayUse(ReportDefinition report, String accountId, String action, String resourceArn) {
        ParquetEmitter.Delivery delivery = ParquetEmitter.Delivery.report(report.getS3Region(), accountId);
        Map<String, List<String>> calledInBucketRegion = IamConditionContextResolver.regionCalledContext(
                s3.findBucketRegion(report.getS3Bucket()).orElse(null));
        return serviceCalls.authorize(delivery.service(), action, resourceArn, delivery.sourceArn(), accountId,
                calledInBucketRegion) == Decision.ALLOW;
    }
}
