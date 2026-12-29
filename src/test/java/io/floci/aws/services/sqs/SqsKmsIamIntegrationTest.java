package io.floci.aws.services.sqs;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ServiceKeyTestSupport;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequestEntry;
import software.amazon.awssdk.services.sqs.model.SqsException;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A send to or a receive from an SQS queue encrypted with a customer managed key is checked for the AWS KMS requests
 * SQS makes as the caller on that key, as the Amazon SQS Developer Guide gives them: a producer needs
 * {@code kms:GenerateDataKey} and {@code kms:Decrypt}, a consumer {@code kms:Decrypt} on every key a message it
 * receives was encrypted with. A queue encrypted with the AWS managed key or with SQS-owned keys needs no permission
 * of a caller of its own account.
 *
 * <p>Each caller here is a user made for the assertions that use it: SQS keeps a data key for the requester, so a user
 * that has been allowed once is not asked again until the queue's reuse period ends.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class SqsKmsIamIntegrationTest extends ServiceKeyTestSupport<SqsClient> {


    SqsKmsIamIntegrationTest() {
        super(SqsClient::builder, "sqs:*");
    }

    @Test
    void aGenerateDataKeyDenyOnTheKeyRefusesSendingButNotReceiving() {
        String key = key();
        String queue = queue(key);
        admin.sendMessage(r -> r.queueUrl(queue).messageBody("kept"));
        asUser(denied("kms:GenerateDataKey", key), sqs -> {
            assertDenied(() -> sqs.sendMessage(r -> r.queueUrl(queue).messageBody("refused")));
            assertDenied(() -> sqs.sendMessageBatch(r -> r.queueUrl(queue).entries(entry("a", "refused"),
                    entry("b", "refused"))));
            assertEquals(List.of("kept"), bodies(sqs.receiveMessage(r -> r.queueUrl(queue).visibilityTimeout(0))));
        });
        assertEquals(List.of("kept"), bodies(admin.receiveMessage(r -> r.queueUrl(queue)
                .maxNumberOfMessages(10).visibilityTimeout(0))));
    }

    @Test
    void aDecryptDenyOnTheKeyRefusesSendingAndReceiving() {
        String key = key();
        String queue = queue(key);
        admin.sendMessage(r -> r.queueUrl(queue).messageBody("kept"));
        asUser(denied("kms:Decrypt", key), sqs -> {
            assertDenied(() -> sqs.sendMessage(r -> r.queueUrl(queue).messageBody("refused")));
            assertDenied(() -> sqs.receiveMessage(r -> r.queueUrl(queue)));
        });
        assertEquals(List.of("kept"), bodies(admin.receiveMessage(r -> r.queueUrl(queue)
                .maxNumberOfMessages(10))));
    }

    @Test
    void aCallerAllowedSqsAloneIsRefusedOnACustomerManagedKey() {
        String queue = queue(key());
        admin.sendMessage(r -> r.queueUrl(queue).messageBody("kept"));
        asUser(service(), sqs -> {
            assertDenied(() -> sqs.sendMessage(r -> r.queueUrl(queue).messageBody("refused")));
            assertDenied(() -> sqs.receiveMessage(r -> r.queueUrl(queue)));
        });
    }

    @Test
    void anAllowOnTheKeyLetsTheCallerSendAndReceive() {
        String key = key();
        String queue = queue(key);
        asUser(service(allowed("kms:GenerateDataKey", key), allowed("kms:Decrypt", key)), sqs -> {
            sqs.sendMessage(r -> r.queueUrl(queue).messageBody("sent"));
            sqs.sendMessageBatch(r -> r.queueUrl(queue).entries(entry("a", "batched")));
            assertEquals(List.of("batched", "sent"), bodies(sqs.receiveMessage(r -> r.queueUrl(queue)
                    .maxNumberOfMessages(10))));
        });
    }

    /** The key a queue names by an alias is the one the alias points at when a message is sent. */
    @Test
    void aQueueNamedByAnAliasIsCheckedOnTheKeyItResolvesTo() {
        String first = key();
        String second = key();
        String alias = "alias/sqs-kms-" + UUID.randomUUID();
        kms.createAlias(r -> r.aliasName(alias).targetKeyId(first));
        String queue = queue(alias);
        admin.sendMessage(r -> r.queueUrl(queue).messageBody("old"));
        asUser(denied("kms:Decrypt", first), sqs -> {
            assertDenied(() -> sqs.sendMessage(r -> r.queueUrl(queue).messageBody("refused")));
            assertDenied(() -> sqs.receiveMessage(r -> r.queueUrl(queue)));
        });

        kms.updateAlias(r -> r.aliasName(alias).targetKeyId(second));

        asUser(denied("kms:Decrypt", second), sqs ->
                assertDenied(() -> sqs.sendMessage(r -> r.queueUrl(queue).messageBody("refused"))));
        // A message sent under the key before the change stays under it: reading the queue still needs that key.
        asUser(denied("kms:Decrypt", first), sqs -> {
            sqs.sendMessage(r -> r.queueUrl(queue).messageBody("new"));
            assertDenied(() -> sqs.receiveMessage(r -> r.queueUrl(queue)));
        });
    }

    @Test
    void changingTheQueuesKeyLeavesEarlierMessagesUnderTheirKey() {
        String first = key();
        String second = key();
        String queue = queue(first);
        admin.sendMessage(r -> r.queueUrl(queue).messageBody("old"));
        admin.setQueueAttributes(r -> r.queueUrl(queue)
                .attributes(Map.of(QueueAttributeName.KMS_MASTER_KEY_ID, second)));
        asUser(denied("kms:Decrypt", first), sqs -> {
            sqs.sendMessage(r -> r.queueUrl(queue).messageBody("new"));
            assertDenied(() -> sqs.receiveMessage(r -> r.queueUrl(queue)));
        });
        asUser(denied("kms:Decrypt", second), sqs -> {
            assertDenied(() -> sqs.sendMessage(r -> r.queueUrl(queue).messageBody("refused")));
            assertDenied(() -> sqs.receiveMessage(r -> r.queueUrl(queue)));
        });
        asUser(everything(), sqs -> assertEquals(List.of("new", "old"), bodies(sqs.receiveMessage(r -> r.queueUrl(queue)
                .maxNumberOfMessages(10)))));
    }

    /** KMS refuses a key it cannot use whatever the policies allow, in its own words. */
    @Test
    void aKeyKmsNoLongerUsesRefusesSending() {
        String disabled = key();
        String disabledQueue = queue(disabled);
        String doomed = key();
        String doomedQueue = queue(doomed);
        kms.disableKey(r -> r.keyId(disabled));
        kms.scheduleKeyDeletion(r -> r.keyId(doomed).pendingWindowInDays(7));
        asUser(everything(), sqs -> {
            assertEquals("KMS.DisabledException", assertThrows(SqsException.class, () -> sqs.sendMessage(
                    r -> r.queueUrl(disabledQueue).messageBody("refused"))).awsErrorDetails().errorCode());
            assertEquals("KMS.KMSInvalidStateException", assertThrows(SqsException.class, () -> sqs.sendMessage(
                    r -> r.queueUrl(doomedQueue).messageBody("refused"))).awsErrorDetails().errorCode());
        });
    }

    /** The requests SQS makes are made via SQS, the value of kms:ViaService the guide gives for a queue's key. */
    @Test
    void theRequestsAreMadeViaSqs() {
        String key = key();
        String queue = queue(key);
        asUser(service(allowed("kms:*", key, equal("kms:ViaService", "sqs.us-east-1.amazonaws.com"))), sqs -> {
            sqs.sendMessage(r -> r.queueUrl(queue).messageBody("sent"));
            assertEquals(List.of("sent"), bodies(sqs.receiveMessage(r -> r.queueUrl(queue).visibilityTimeout(0))));
        });
        asUser(service(allowed("kms:*", key, equal("kms:ViaService", "sns.us-east-1.amazonaws.com"))), sqs -> {
            assertDenied(() -> sqs.sendMessage(r -> r.queueUrl(queue).messageBody("refused")));
            assertDenied(() -> sqs.receiveMessage(r -> r.queueUrl(queue)));
        });
    }

    /**
     * The AWS managed key's policy lets every principal of its account use it through SQS, and SQS-owned keys are not a
     * KMS key at all, so neither needs a permission of the caller's own; an explicit Deny overrides the managed key's
     * policy as it does any allow.
     */
    @Test
    void aQueueOnTheAwsManagedKeyOrSqsOwnedKeysNeedsNoKmsPermission() {
        String managed = queue("alias/aws/sqs");
        String owned = queue(Map.of(QueueAttributeName.SQS_MANAGED_SSE_ENABLED, "true"));
        String plain = queue(Map.of());
        asUser(service(), sqs -> {
            for (String queue : List.of(managed, owned, plain)) {
                sqs.sendMessage(r -> r.queueUrl(queue).messageBody("sent"));
                assertEquals(List.of("sent"), bodies(sqs.receiveMessage(r -> r.queueUrl(queue))), queue);
            }
        });
        asUser(denied("kms:*", "*"), sqs -> {
            assertDenied(() -> sqs.sendMessage(r -> r.queueUrl(managed).messageBody("refused")));
            for (String queue : List.of(owned, plain)) {
                sqs.sendMessage(r -> r.queueUrl(queue).messageBody("sent"));
            }
        });
    }

    /**
     * A queue of another account is encrypted with a key of that account, which needs its policy to name the caller's
     * account as well as the caller's own policies to allow it.
     */
    @Test
    void anotherAccountsQueueNeedsItsKeysPolicy() {
        KmsClient keys = owner.client(KmsClient.builder());
        SqsClient queues = owner.client(SqsClient.builder());
        String key = keys.createKey().keyMetadata().arn();
        String queue = queues.createQueue(r -> r.queueName("sqs-kms-" + UUID.randomUUID())
                .attributes(Map.of(QueueAttributeName.KMS_MASTER_KEY_ID, key))).queueUrl();
        String queueArn = queues.getQueueAttributes(r -> r.queueUrl(queue)
                .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
        queues.setQueueAttributes(r -> r.queueUrl(queue).attributes(Map.of(QueueAttributeName.POLICY,
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":\"*\","
                        + "\"Action\":\"sqs:*\",\"Resource\":\"" + queueArn + "\"}]}")));
        queues.sendMessage(r -> r.queueUrl(queue).messageBody("kept"));

        asUser(everything(), sqs -> {
            assertDenied(() -> sqs.sendMessage(r -> r.queueUrl(queue).messageBody("refused")));
            assertDenied(() -> sqs.receiveMessage(r -> r.queueUrl(queue)));
        });

        keys.putKeyPolicy(r -> r.keyId(key).policy(keyPolicy(owner, account)));

        asUser(everything(), sqs -> {
            sqs.sendMessage(r -> r.queueUrl(queue).messageBody("sent"));
            assertEquals(List.of("kept", "sent"), bodies(sqs.receiveMessage(r -> r.queueUrl(queue)
                    .maxNumberOfMessages(10).visibilityTimeout(0))));
        });
        asUser(denied("kms:GenerateDataKey", key), sqs ->
                assertDenied(() -> sqs.sendMessage(r -> r.queueUrl(queue).messageBody("refused"))));
        asUser(service(), sqs -> assertDenied(() -> sqs.receiveMessage(r -> r.queueUrl(queue))));
    }

    /** The Query protocol answers in the code the guide's KMS errors have there. */
    @Test
    void theQueryProtocolAnswersAKeyRefusalInKmsWords() throws Exception {
        String key = key();
        String queue = queue(key);
        admin.sendMessage(r -> r.queueUrl(queue).messageBody("kept"));
        AccessKey user = account.user(denied("kms:Decrypt", key));
        AwsRequestSigner signer = AwsRequestSigner.signedAs(user.accessKeyId(), user.secretAccessKey(), "sqs");
        for (Map.Entry<String, Map<String, String>> request : Map.of(
                "SendMessage", Map.of("QueueUrl", queue, "MessageBody", "refused"),
                "ReceiveMessage", Map.of("QueueUrl", queue)).entrySet()) {
            Response refused = SignedRestRequests.query(AwsTestClients.endpoint(), signer, request.getKey(),
                    "2012-11-05", request.getValue());
            assertEquals(400, refused.statusCode(), refused.asString());
            assertThat(refused.asString(), containsString("<Code>KMS.AccessDeniedException</Code>"));
            assertThat(refused.asString(), containsString("kms:Decrypt"));
        }
    }

    /** A receive that returns no message asks KMS for nothing, so only one that returns a message is checked. */
    @Test
    void aReceiveReturningNoMessageNeedsNoKeyAndOneReturningAMessageDoes() {
        String encrypted = queue(key());
        String plain = queue(Map.of());
        asUser(service(), sqs -> {
            assertThat(sqs.receiveMessage(r -> r.queueUrl(plain)).messages(), is(empty()));
            assertThat(sqs.receiveMessage(r -> r.queueUrl(encrypted)).messages(), is(empty()));
        });
        admin.sendMessage(r -> r.queueUrl(encrypted).messageBody("kept"));
        asUser(service(), sqs -> assertDenied(() -> sqs.receiveMessage(r -> r.queueUrl(encrypted))));
        assertEquals(List.of("kept"), bodies(admin.receiveMessage(r -> r.queueUrl(encrypted))));
    }

    /**
     * A poll that waits can return a message sent after it began: the caller is checked for it then, and the message
     * is put back, visible, when the caller may not decrypt it.
     */
    @Test
    void aPollThatWaitsIsCheckedForAMessageItReturnsAndTheMessageIsPutBackWhenRefused() {
        String queue = queue(key());
        asUser(service(), sqs -> {
            CompletableFuture<Void> sender = CompletableFuture.runAsync(() -> {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                admin.sendMessage(r -> r.queueUrl(queue).messageBody("late"));
            });
            assertDenied(() -> sqs.receiveMessage(r -> r.queueUrl(queue).waitTimeSeconds(10)));
            sender.join();
        });
        assertEquals(List.of("late"), bodies(admin.receiveMessage(r -> r.queueUrl(queue))));
    }

    /**
     * The requests carry the queue's ARN as the encryption context, which the guide has the key policy condition on
     * through {@code kms:EncryptionContext:aws:sqs:arn}, and are made through SQS, the service
     * {@code aws:CalledVia} names.
     */
    @Test
    void theRequestsCarryTheQueuesArnAsContextAndSqsAsTheServiceCalledVia() {
        String key = key();
        String queue = queue(key);
        String queueArn = admin.getQueueAttributes(r -> r.queueUrl(queue)
                .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
        admin.sendMessage(r -> r.queueUrl(queue).messageBody("kept"));
        asUser(service(allowed("kms:*", key, equal("kms:EncryptionContext:aws:sqs:arn", queueArn))), sqs -> {
            sqs.sendMessage(r -> r.queueUrl(queue).messageBody("sent"));
            assertEquals(List.of("kept", "sent"), bodies(sqs.receiveMessage(r -> r.queueUrl(queue)
                    .maxNumberOfMessages(10).visibilityTimeout(0))));
        });
        asUser(service(allowed("kms:*", key, equal("kms:EncryptionContext:aws:sqs:arn", queueArn + "-other"))),
                sqs -> {
                    assertDenied(() -> sqs.sendMessage(r -> r.queueUrl(queue).messageBody("refused")));
                    assertDenied(() -> sqs.receiveMessage(r -> r.queueUrl(queue)));
                });
        asUser(deniedVia("sqs.amazonaws.com"), sqs -> {
            assertDenied(() -> sqs.sendMessage(r -> r.queueUrl(queue).messageBody("refused")));
            assertDenied(() -> sqs.receiveMessage(r -> r.queueUrl(queue)));
        });
        asUser(deniedVia("sns.amazonaws.com"), sqs -> {
            sqs.sendMessage(r -> r.queueUrl(queue).messageBody("sent too"));
            assertEquals(3, sqs.receiveMessage(r -> r.queueUrl(queue).maxNumberOfMessages(10)).messages().size());
        });
    }

    /** KMS refuses a key it cannot use whatever the policies allow: a message under one stays in the queue. */
    @Test
    void aMessageUnderAKeyKmsNoLongerUsesIsRefusedOnReceiveInKmsWordsAndStaysInTheQueue() {
        String disabled = key();
        String disabledQueue = queue(disabled);
        String doomed = key();
        String doomedQueue = queue(doomed);
        admin.sendMessage(r -> r.queueUrl(disabledQueue).messageBody("kept"));
        admin.sendMessage(r -> r.queueUrl(doomedQueue).messageBody("kept"));
        kms.disableKey(r -> r.keyId(disabled));
        kms.scheduleKeyDeletion(r -> r.keyId(doomed).pendingWindowInDays(7));
        asUser(everything(), sqs -> {
            assertEquals("KMS.DisabledException", assertThrows(SqsException.class, () -> sqs.receiveMessage(
                    r -> r.queueUrl(disabledQueue))).awsErrorDetails().errorCode());
            assertEquals("KMS.KMSInvalidStateException", assertThrows(SqsException.class, () -> sqs.receiveMessage(
                    r -> r.queueUrl(doomedQueue))).awsErrorDetails().errorCode());
        });
        kms.enableKey(r -> r.keyId(disabled));
        assertEquals(List.of("kept"), bodies(admin.receiveMessage(r -> r.queueUrl(disabledQueue))));
    }

    /**
     * A message move task reads the source's messages and writes them to the destination: the caller needs
     * {@code kms:Decrypt} on the keys of the messages and {@code kms:GenerateDataKey} and {@code kms:Decrypt} on the
     * destination's key, and nothing moves when it lacks one.
     */
    @Test
    void aMessageMoveNeedsDecryptOnTheSourcesKeyAndTheDestinationsKeyAsASend() {
        String sourceKey = key();
        String destinationKey = key();
        String deadLetter = queue(sourceKey);
        String destination = queue(destinationKey);
        redrivingInto(deadLetter);
        String deadLetterArn = queueArn(deadLetter);
        String destinationArn = queueArn(destination);
        admin.sendMessage(r -> r.queueUrl(deadLetter).messageBody("moved"));
        for (String policy : List.of(denied("kms:Decrypt", sourceKey), denied("kms:GenerateDataKey", destinationKey),
                denied("kms:Decrypt", destinationKey), service())) {
            asUser(policy, sqs -> assertDenied(() -> sqs.startMessageMoveTask(
                    r -> r.sourceArn(deadLetterArn).destinationArn(destinationArn))));
        }
        assertEquals(List.of("moved"), bodies(admin.receiveMessage(r -> r.queueUrl(deadLetter)
                .visibilityTimeout(0))));

        asUser(everything(), sqs -> sqs.startMessageMoveTask(
                r -> r.sourceArn(deadLetterArn).destinationArn(destinationArn)));

        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100)).until(() ->
                List.of("moved").equals(bodies(admin.receiveMessage(r -> r.queueUrl(destination)))));
    }

    /** Without a destination a message goes back to the queue it came from, which is written as a send. */
    @Test
    void aMessageMoveWithoutADestinationIsCheckedOnTheKeyOfTheQueueTheMessagesCameFrom() {
        String originKey = key();
        String origin = queue(originKey);
        String deadLetter = queue(Map.of());
        String deadLetterArn = queueArn(deadLetter);
        admin.setQueueAttributes(r -> r.queueUrl(origin).attributes(Map.of(
                QueueAttributeName.REDRIVE_POLICY,
                "{\"deadLetterTargetArn\":\"" + deadLetterArn + "\",\"maxReceiveCount\":\"1\"}")));
        admin.sendMessage(r -> r.queueUrl(origin).messageBody("returned"));
        admin.receiveMessage(r -> r.queueUrl(origin).visibilityTimeout(0));
        admin.receiveMessage(r -> r.queueUrl(origin).visibilityTimeout(0));
        asUser(denied("kms:GenerateDataKey", originKey), sqs -> assertDenied(() ->
                sqs.startMessageMoveTask(r -> r.sourceArn(deadLetterArn))));

        asUser(everything(), sqs -> sqs.startMessageMoveTask(r -> r.sourceArn(deadLetterArn)));

        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100)).until(() ->
                "1".equals(admin.getQueueAttributes(r -> r.queueUrl(origin)
                        .attributeNames(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES))
                        .attributes().get(QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES)));
    }

    @Test
    void aMessageMoveUnderAKeyKmsNoLongerUsesIsRefusedInKmsWords() {
        String sourceKey = key();
        String destinationKey = key();
        String deadLetter = queue(sourceKey);
        String destination = queue(destinationKey);
        redrivingInto(deadLetter);
        String deadLetterArn = queueArn(deadLetter);
        String destinationArn = queueArn(destination);
        admin.sendMessage(r -> r.queueUrl(deadLetter).messageBody("kept"));
        kms.disableKey(r -> r.keyId(destinationKey));
        asUser(everything(), sqs -> assertEquals("KMS.DisabledException", assertThrows(SqsException.class, () ->
                sqs.startMessageMoveTask(r -> r.sourceArn(deadLetterArn).destinationArn(destinationArn)))
                .awsErrorDetails().errorCode()));
        kms.enableKey(r -> r.keyId(destinationKey));
        kms.scheduleKeyDeletion(r -> r.keyId(sourceKey).pendingWindowInDays(7));
        asUser(everything(), sqs -> assertEquals("KMS.KMSInvalidStateException", assertThrows(SqsException.class, () ->
                sqs.startMessageMoveTask(r -> r.sourceArn(deadLetterArn).destinationArn(destinationArn)))
                .awsErrorDetails().errorCode()));
    }

    /**
     * A throttled move task keeps asking for each message it moves: one that reached the source after the task
     * started, under a key the caller may not decrypt, is left in the source and the task ends FAILED.
     */
    @Test
    void aThrottledMessageMoveStopsAtAMessageUnderAKeyTheCallerMayNotDecrypt() {
        String earlierKey = key();
        String lateKey = key();
        String deadLetter = queue(earlierKey);
        String destination = queue(Map.of());
        redrivingInto(deadLetter);
        String deadLetterArn = queueArn(deadLetter);
        String destinationArn = queueArn(destination);
        admin.sendMessage(r -> r.queueUrl(deadLetter).messageBody("first"));
        admin.sendMessage(r -> r.queueUrl(deadLetter).messageBody("second"));
        admin.sendMessage(r -> r.queueUrl(deadLetter).messageBody("third"));

        asUser(denied("kms:Decrypt", lateKey), sqs -> {
            sqs.startMessageMoveTask(r -> r.sourceArn(deadLetterArn).destinationArn(destinationArn)
                    .maxNumberOfMessagesPerSecond(1));
            admin.setQueueAttributes(r -> r.queueUrl(deadLetter)
                    .attributes(Map.of(QueueAttributeName.KMS_MASTER_KEY_ID, lateKey)));
            admin.sendMessage(r -> r.queueUrl(deadLetter).messageBody("late"));

            await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(100)).until(() ->
                    !"RUNNING".equals(sqs.listMessageMoveTasks(r -> r.sourceArn(deadLetterArn))
                            .results().getFirst().status()));
            assertEquals("FAILED", sqs.listMessageMoveTasks(r -> r.sourceArn(deadLetterArn)).results().getFirst()
                    .status());
            String reason = sqs.listMessageMoveTasks(r -> r.sourceArn(deadLetterArn)).results().getFirst()
                    .failureReason();
            assertThat(reason, containsString("KMS.AccessDeniedException"));
            assertThat(reason, containsString("kms:Decrypt"));
        });

        assertEquals(List.of("late"), bodies(admin.receiveMessage(r -> r.queueUrl(deadLetter)
                .visibilityTimeout(0))));
        assertEquals(List.of("first", "second", "third"), bodies(admin.receiveMessage(r ->
                r.queueUrl(destination).maxNumberOfMessages(10))));
    }

    private static SendMessageBatchRequestEntry entry(String id, String body) {
        return SendMessageBatchRequestEntry.builder().id(id).messageBody(body).build();
    }

    private static List<String> bodies(ReceiveMessageResponse response) {
        return response.messages().stream().map(Message::body).sorted().toList();
    }

    private static void assertDenied(Runnable call) {
        SqsException refused = assertThrows(SqsException.class, call::run);
        assertEquals("KMS.AccessDeniedException", refused.awsErrorDetails().errorCode());
        assertTrue(refused.getMessage().contains("kms:"), refused.getMessage());
    }

    private String queueArn(String queueUrl) {
        return admin.getQueueAttributes(r -> r.queueUrl(queueUrl)
                .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
    }

    /** A queue whose redrive policy targets {@code deadLetterQueue}, which makes that queue a source for a move. */
    private void redrivingInto(String deadLetterQueue) {
        String deadLetterArn = queueArn(deadLetterQueue);
        admin.createQueue(r -> r.queueName("sqs-kms-source-" + UUID.randomUUID())
                .attributes(Map.of(QueueAttributeName.REDRIVE_POLICY,
                        "{\"deadLetterTargetArn\":\"" + deadLetterArn + "\",\"maxReceiveCount\":\"2\"}")));
    }

    /** A queue of the account encrypted with {@code keyId}, a key's ARN, ID or alias. */
    private String queue(String keyId) {
        return queue(Map.of(QueueAttributeName.KMS_MASTER_KEY_ID, keyId));
    }

    private String queue(Map<QueueAttributeName, String> attributes) {
        return admin.createQueue(r -> r.queueName("sqs-kms-" + UUID.randomUUID())
                .attributes(attributes)).queueUrl();
    }
}
