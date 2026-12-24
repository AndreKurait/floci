package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.amazonmq.AmazonMqService;
import io.floci.aws.services.msk.MskService;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.sqs.SqsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/**
 * Refuses CreateEventSourceMapping a source that does not exist, with IAM enforcement on or off, where and as AWS's
 * evaluation suite records AWS doing it (https://github.com/aws/aws-emulator-evaluation-suite).
 */
@ApplicationScoped
public class EventSourceLookup {

    private final SqsService queues;
    private final AmazonMqService brokers;
    private final MskService clusters;
    private final SecretsManagerService secretsManager;

    @Inject
    public EventSourceLookup(SqsService queues, AmazonMqService brokers, MskService clusters,
                             SecretsManagerService secretsManager) {
        this.queues = queues;
        this.brokers = brokers;
        this.clusters = clusters;
        this.secretsManager = secretsManager;
    }

    /**
     * Comes before the role's permissions: the refusal is recorded for a role that has none. A queue of an account
     * other than the function's is left to the permission check, which does not tell whether it exists.
     */
    void requireQueue(String functionArn, String queueArn, String queueUrl) {
        AwsArnUtils.Arn queue = AwsArnUtils.parse(queueArn);
        if (queue.accountId().equals(AwsArnUtils.parse(functionArn).accountId())
                && !queues.queueExists(queueUrl, queue.region())) {
            throw new AwsException("InvalidParameterValueException", "Error occurred while ReceiveMessage. SQS Error "
                    + "Code: AWS.SimpleQueueService.NonExistentQueue. SQS Error Message: The specified queue does not "
                    + "exist.", 400);
        }
    }

    /**
     * Comes after the role's permissions, for an Amazon MQ broker, an Amazon MSK cluster and the secrets of a
     * DocumentDB mapping. What AWS answers for a DocumentDB cluster that does not exist is not recorded, so it is not
     * looked up; neither is a secret of another source.
     *
     * @param secrets the secrets the mapping signs in with, each an ARN or a name in the account of {@code functionArn}
     */
    void requireSource(String functionArn, String sourceArn, List<String> secrets) {
        AwsArnUtils.Arn source = AwsArnUtils.parse(sourceArn);
        if (EventSourceMappingSettings.isBroker(sourceArn) && !brokers.brokerExists(sourceArn)) {
            // AWS's text names the member, not the ARN.
            throw noSuch("The broker resource: eventSourceArn you requested does not exist.");
        }
        if (AwsArnUtils.isArnFor(sourceArn, "kafka", "cluster")
                && clusters.getClusterForAccount(source.accountId(), sourceArn).isEmpty()) {
            throw noSuch("The cluster resource: " + sourceArn + " you requested does not exist.");
        }
        if (EventSourceMappingSettings.isDocumentDb(sourceArn) && secrets.stream().filter(secret -> !secret.isEmpty())
                .anyMatch(secret -> !secretExists(secret, functionArn, source.region()))) {
            throw new AwsException("InvalidParameterValueException",
                    "Lambda received ResourceNotFoundException from Secrets Manager.", 400);
        }
    }

    private boolean secretExists(String secret, String functionArn, String region) {
        String owner = AwsArnUtils.parse(AwsArnUtils.isArn(secret) ? secret : functionArn).accountId();
        return secretsManager.findArn(owner, secret, region).isPresent();
    }

    private static AwsException noSuch(String message) {
        return new AwsException("ResourceNotFoundException", message, 404);
    }
}
