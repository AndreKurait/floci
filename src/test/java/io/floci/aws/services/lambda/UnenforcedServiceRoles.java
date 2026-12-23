package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsKeyAuthorizer;
import io.floci.aws.services.sqs.SqsService;
import tools.jackson.databind.ObjectMapper;

import static org.mockito.Mockito.mock;

/** Service roles with IAM enforcement off, for a test of what a service does with one: every operation runs. */
final class UnenforcedServiceRoles extends ServiceRoleCallAuthorizer {

    private UnenforcedServiceRoles() {
        super(null, null, null, null, null, null, null);
    }

    static ServiceRoleCallAuthorizer unenforced() {
        return new UnenforcedServiceRoles();
    }

    static StreamBatchFailures batchFailures(SqsService sqs, SnsService sns, S3Service s3, ObjectMapper mapper,
                                             EmulatorConfig config) {
        return batchFailures(sqs, sns, s3, mock(FailedBatchBucketAccess.class), mapper, config);
    }

    static StreamBatchFailures batchFailures(SqsService sqs, SnsService sns, S3Service s3,
                                             FailedBatchBucketAccess bucketAccess, ObjectMapper mapper,
                                             EmulatorConfig config) {
        return batchFailures(sqs, sns, s3, bucketAccess, mapper, config, mock(SqsKeyAuthorizer.class),
                mock(SnsKeyAuthorizer.class));
    }

    static StreamBatchFailures batchFailures(SqsService sqs, SnsService sns, S3Service s3,
                                             FailedBatchBucketAccess bucketAccess, ObjectMapper mapper,
                                             EmulatorConfig config, SqsKeyAuthorizer sqsKeys,
                                             SnsKeyAuthorizer snsKeys) {
        return new StreamBatchFailures(sqs, sns, s3, bucketAccess, mapper, config, new UnenforcedServiceRoles(),
                sqsKeys, snsKeys);
    }

    @Override
    public void runWithServiceRole(String service, String roleArn, String action, String resourceArn, String account,
                                   String region, Runnable operation) {
        operation.run();
    }

    @Override
    public void runAsServiceRole(String service, String roleArn, String account, String region, Runnable operation) {
        operation.run();
    }
}
