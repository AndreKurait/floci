package io.floci.aws.services.sns;

import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.firehose.model.Record;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.firehose.FirehoseClient;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Under IAM enforcement a topic delivers to a Firehose subscription as its {@code SubscriptionRoleArn}: a role that
 * trusts SNS and may put records on the stream. What the role may not deliver goes to the subscription's dead-letter
 * queue.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SnsFirehoseRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @Inject
    SnsService sns;

    @Inject
    SqsService sqs;

    @Inject
    IamService iam;

    @InjectSpy
    FirehoseService firehose;

    private final long suffix = System.nanoTime();
    private final String role = "sns-firehose-" + suffix;
    private final String stream = "sns-stream-" + suffix;
    private final String streamArn = "arn:aws:firehose:us-east-1:" + ACCOUNT + ":deliverystream/" + stream;
    private String topicArn;
    private String queueUrl;

    @BeforeEach
    void setUp() {
        topicArn = sns.createTopic("sns-firehose-" + suffix, null, null, REGION).getTopicArn();
        String queueArn = "arn:aws:sqs:us-east-1:" + ACCOUNT + ":sns-firehose-dlq-" + suffix;
        queueUrl = sqs.createQueue("sns-firehose-dlq-" + suffix, Map.of("Policy", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"sns.amazonaws.com"},
                "Action":"sqs:SendMessage","Resource":"%s","Condition":{"ArnEquals":{"aws:SourceArn":"%s"}}}]}"""
                .formatted(queueArn, topicArn)), REGION).getQueueUrl();
        createRole("sns.amazonaws.com");
        sns.subscribe(topicArn, "firehose", streamArn, REGION, Map.of(
                "SubscriptionRoleArn", "arn:aws:iam::" + ACCOUNT + ":role/" + role,
                "RawMessageDelivery", "true",
                "RedrivePolicy", "{\"deadLetterTargetArn\":\"" + queueArn + "\"}"));
    }

    @AfterEach
    void cleanUp() {
        sns.deleteTopic(topicArn, REGION);
        sqs.deleteQueue(queueUrl, REGION);
        deleteRole();
    }

    @Test
    void aRoleThatMayNotPutRecordsOnTheStreamDeliversNothingToIt() {
        allow("arn:aws:firehose:us-east-1:" + ACCOUNT + ":deliverystream/another");

        sns.publish(topicArn, null, "refused", null, REGION);

        verify(firehose, never()).putRecord(any(), any(), any(), any());
        assertEquals(List.of("refused"), deadLetters());

        allow(streamArn);
        sns.publish(topicArn, null, "delivered", null, REGION);

        verify(firehose).putRecord(eq(ACCOUNT), eq(REGION), eq(stream), any(Record.class));
        assertEquals(List.of(), deadLetters());
    }

    // Catches: a message put into an encrypted stream as a role that may not use its key.
    @Test
    void aRoleThatMayNotUseTheStreamsKeyDeliversNothing() {
        String records = statement("Allow", "firehose:PutRecord", streamArn);
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1);
             FirehoseClient streams = AwsTestClients.create(FirehoseClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String key = kms.createKey().keyMetadata().arn();
            streams.createDeliveryStream(request -> request.deliveryStreamName(stream)
                    .deliveryStreamEncryptionConfigurationInput(input -> input.keyType("CUSTOMER_MANAGED_CMK")
                            .keyARN(key))
                    .extendedS3DestinationConfiguration(s3 -> s3.bucketARN("arn:aws:s3:::sns-firehose")
                            .roleARN("arn:aws:iam::" + ACCOUNT + ":role/delivery")));
            iam.putRolePolicy(role, "Records", policyOf(records + ","
                    + statement("Allow", "kms:GenerateDataKey", key)));
            sns.publish(topicArn, null, "refused", null, REGION);
            verify(firehose, never()).putRecord(any(), any(), any(), any());
            assertEquals(List.of("refused"), deadLetters());

            iam.putRolePolicy(role, "Records", policyOf(records + ","
                    + statement("Allow", List.of("kms:GenerateDataKey", "kms:Decrypt"), key)));
            sns.publish(topicArn, null, "delivered", null, REGION);
            verify(firehose).putRecord(eq(ACCOUNT), eq(REGION), eq(stream), any(Record.class));
            assertEquals(List.of(), deadLetters());
            streams.deleteDeliveryStream(request -> request.deliveryStreamName(stream));
        }
    }

    @Test
    void aRoleThatDoesNotTrustSnsDeliversNothing() {
        deleteRole();
        createRole("firehose.amazonaws.com");
        allow(streamArn);

        sns.publish(topicArn, null, "refused", null, REGION);

        verify(firehose, never()).putRecord(any(), any(), any(), any());
        assertEquals(List.of("refused"), deadLetters());
    }

    private void createRole(String trusted) {
        iam.createRole(role, "/", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
                "Action":"sts:AssumeRole"}]}""".formatted(trusted), null, 0, null);
        allow("arn:aws:firehose:us-east-1:" + ACCOUNT + ":deliverystream/none");
    }

    private void deleteRole() {
        iam.deleteRolePolicy(role, "Records");
        iam.deleteRole(role);
    }

    private void allow(String deliveryStream) {
        iam.putRolePolicy(role, "Records", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"firehose:PutRecord",
                "Resource":"%s"}]}""".formatted(deliveryStream));
    }

    /** The bodies the dead-letter queue received since it was last read. */
    private List<String> deadLetters() {
        List<Message> received = sqs.receiveMessage(queueUrl, 10, 30, 0, REGION);
        return received.stream().map(Message::getBody).toList();
    }
}
