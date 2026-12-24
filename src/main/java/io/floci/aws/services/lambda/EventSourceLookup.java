package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.sqs.SqsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Refuses CreateEventSourceMapping a source that does not exist, with IAM enforcement on or off, where and as AWS's
 * evaluation suite records AWS doing it (https://github.com/aws/aws-emulator-evaluation-suite).
 */
@ApplicationScoped
public class EventSourceLookup {

    private final SqsService queues;

    @Inject
    public EventSourceLookup(SqsService queues) {
        this.queues = queues;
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
}
