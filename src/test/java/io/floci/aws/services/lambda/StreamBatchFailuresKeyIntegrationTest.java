package io.floci.aws.services.lambda;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforced, Lambda sends the record of a discarded stream batch to an SQS or SNS destination as the
 * function's execution role: for a queue or topic encrypted with a customer's KMS key the role needs
 * {@code kms:GenerateDataKey} and {@code kms:Decrypt} on the key, and the key has to be enabled. The poller's
 * thread, as this test's, has no caller of its own.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StreamBatchFailuresKeyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final StreamBatchFailures.DiscardedBatch BATCH = new StreamBatchFailures.DiscardedBatch(
            "DDBStreamBatchInfo", "shardId-000000000000", "s1", "s1",
            "2026-10-20T12:07:26Z", "2026-10-20T12:07:26Z", 1,
            "arn:aws:dynamodb:us-east-1:000000000000:table/t/stream/2026-08-01T00:00:00.000", () -> "{\"Records\":[]}");

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    StreamBatchFailures failures;

    @Inject
    IamService iam;

    @Inject
    LambdaFunctionStore functions;

    private final String name = "on-failure-key-" + UUID.randomUUID();
    private SqsClient sqs;
    private SnsClient sns;
    private KmsClient kms;
    private String keyArn;
    private LambdaFunction function;
    private String queueUrl;
    private String queueArn;

    @BeforeEach
    void createFunctionAndEncryptedQueue() {
        sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1, endpoint);
        sns = AwsTestClients.create(SnsClient.builder(), "test", Region.US_EAST_1, endpoint);
        kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint);
        keyArn = kms.createKey().keyMetadata().arn();
        queueUrl = sqs.createQueue(request -> request.queueName(name)
                .attributes(Map.of(QueueAttributeName.KMS_MASTER_KEY_ID, keyArn))).queueUrl();
        queueArn = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
        function = new LambdaFunction();
        function.setFunctionName(name);
        function.setVersion("$LATEST");
        function.setRole(iam.createRole(name, "/", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
                "Principal":{"Service":"lambda.amazonaws.com"}}]}""", null, 3600, null).getArn());
        functions.saveForAccount(ACCOUNT, "us-east-1", function);
    }

    @AfterEach
    void remove() {
        try {
            sqs.deleteQueue(request -> request.queueUrl(queueUrl));
            functions.delete("us-east-1", name);
            iam.deleteRolePolicy(name, "Write");
            iam.deleteRole(name);
            kms.scheduleKeyDeletion(request -> request.keyId(keyArn).pendingWindowInDays(7));
        } finally {
            sqs.close();
            sns.close();
            kms.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"kms:GenerateDataKey, kms:Decrypt, 1", "kms:GenerateDataKey, kms:Encrypt, 0",
            "kms:Encrypt, kms:Decrypt, 0"})
    void theExecutionRoleNeedsTheQueuesKeyToSendTheRecord(String generate, String decrypt, int sent) {
        allow(generate, decrypt);

        failures.sendToOnFailureDestination(mapping(queueArn), function.getRole(), BATCH, new InvokeResult(),
                11, StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED);

        List<Message> messages = sqs.receiveMessage(request -> request.queueUrl(queueUrl).maxNumberOfMessages(10)
                .visibilityTimeout(0)).messages();
        assertEquals(sent, messages.size());
        for (Message message : messages) {
            assertTrue(message.body().contains("\"condition\":\"RetryAttemptsExhausted\""), message.body());
        }
    }

    @Test
    void aQueueWhoseKeyIsNotEnabledIsSentNothingUntilItIsEnabledAgain() {
        allow("kms:GenerateDataKey", "kms:Decrypt");
        kms.disableKey(request -> request.keyId(keyArn));

        boolean whileDisabled = failures.sendToOnFailureDestination(mapping(queueArn), function.getRole(), BATCH, new InvokeResult(),
                11, StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED);

        assertFalse(whileDisabled);
        assertEquals(0, sqs.receiveMessage(request -> request.queueUrl(queueUrl).visibilityTimeout(0))
                .messages().size());

        kms.enableKey(request -> request.keyId(keyArn));
        boolean whileEnabled = failures.sendToOnFailureDestination(mapping(queueArn), function.getRole(), BATCH, new InvokeResult(),
                11, StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED);

        assertTrue(whileEnabled);
        assertEquals(1, sqs.receiveMessage(request -> request.queueUrl(queueUrl).visibilityTimeout(0))
                .messages().size());
    }

    @ParameterizedTest
    @CsvSource({"kms:GenerateDataKey, kms:Decrypt, true", "kms:Encrypt, kms:Decrypt, false"})
    void theExecutionRoleNeedsTheTopicsKeyToPublishTheRecord(String generate, String decrypt, boolean sent) {
        String topicArn = sns.createTopic(request -> request.name(name)
                .attributes(Map.of("KmsMasterKeyId", keyArn))).topicArn();
        try {
            String plainQueueUrl = sqs.createQueue(request -> request.queueName(name + "-plain")).queueUrl();
            try {
                String plainQueueArn = sqs.getQueueAttributes(request -> request.queueUrl(plainQueueUrl)
                        .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
                sqs.setQueueAttributes(request -> request.queueUrl(plainQueueUrl).attributes(Map.of(
                        QueueAttributeName.POLICY, "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                                + "\"Principal\":{\"Service\":\"sns.amazonaws.com\"},\"Action\":\"sqs:SendMessage\","
                                + "\"Resource\":\"" + plainQueueArn + "\"}]}")));
                String subscription = sns.subscribe(request -> request.topicArn(topicArn).protocol("sqs")
                        .endpoint(plainQueueArn).returnSubscriptionArn(true)).subscriptionArn();
                sns.setSubscriptionAttributes(request -> request.subscriptionArn(subscription)
                        .attributeName("RawMessageDelivery").attributeValue("true"));
                allow(generate, decrypt);

                boolean result = failures.sendToOnFailureDestination(mapping(topicArn), function.getRole(), BATCH, new InvokeResult(),
                        11, StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED);

                assertEquals(sent, result);
                assertEquals(sent ? 1 : 0, sqs.receiveMessage(request -> request.queueUrl(plainQueueUrl)
                        .maxNumberOfMessages(10).visibilityTimeout(0).waitTimeSeconds(sent ? 5 : 0))
                        .messages().size());
            } finally {
                sqs.deleteQueue(request -> request.queueUrl(plainQueueUrl));
            }
        } finally {
            sns.deleteTopic(request -> request.topicArn(topicArn));
        }
    }

    private void allow(String generate, String decrypt) {
        iam.putRolePolicy(name, "Write", """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":["sqs:SendMessage","sns:Publish"],"Resource":"*"},
                {"Effect":"Allow","Action":["%s","%s"],"Resource":"%s"}]}""".formatted(generate, decrypt, keyArn));
    }

    private EventSourceMapping mapping(String destinationArn) {
        EventSourceMapping mapping = new EventSourceMapping();
        mapping.setUuid("esm-1");
        mapping.setAccountId(ACCOUNT);
        mapping.setRegion("us-east-1");
        mapping.setFunctionName(name);
        mapping.setEventSourceArn(BATCH.streamArn());
        EventSourceMapping.OnFailure onFailure = new EventSourceMapping.OnFailure();
        onFailure.setDestination(destinationArn);
        EventSourceMapping.DestinationConfig destinations = new EventSourceMapping.DestinationConfig();
        destinations.setOnFailure(onFailure);
        mapping.setDestinationConfig(destinations);
        return mapping;
    }
}
