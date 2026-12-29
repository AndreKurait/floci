package io.floci.aws.services.sns;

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
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.PublishBatchRequestEntry;
import software.amazon.awssdk.services.sns.model.SnsException;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A publish to an SNS topic encrypted with a customer managed key is checked for the AWS KMS requests SNS makes as the
 * caller on that key, as the Amazon SNS Developer Guide gives them: a publisher needs {@code kms:GenerateDataKey*} and
 * {@code kms:Decrypt}. A topic encrypted with the AWS managed key needs no permission of a caller of its own account.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class SnsKmsIamIntegrationTest extends ServiceKeyTestSupport<SnsClient> {


    SnsKmsIamIntegrationTest() {
        super(SnsClient::builder, "sns:*");
    }

    @Test
    void aGenerateDataKeyDenyOnTheKeyRefusesPublishing() {
        String key = key();
        String topic = topic(key);
        asUser(denied("kms:GenerateDataKey", key), sns -> {
            assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused")));
            assertDenied(() -> sns.publishBatch(r -> r.topicArn(topic).publishBatchRequestEntries(entry("a"),
                    entry("b"))));
        });
        admin.publish(r -> r.topicArn(topic).message("sent"));
    }

    @Test
    void aDecryptDenyOnTheKeyRefusesPublishing() {
        String key = key();
        String topic = topic(key);
        asUser(denied("kms:Decrypt", key), sns -> {
            assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused")));
            assertDenied(() -> sns.publishBatch(r -> r.topicArn(topic).publishBatchRequestEntries(entry("a"))));
        });
    }

    @Test
    void aCallerAllowedSnsAloneIsRefusedOnACustomerManagedKey() {
        String topic = topic(key());
        asUser(service(), sns -> assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));
    }

    @Test
    void anAllowOnTheKeyLetsTheCallerPublish() {
        String key = key();
        String topic = topic(key);
        asUser(service(allowed("kms:GenerateDataKey", key), allowed("kms:Decrypt", key)), sns -> {
            assertNotNull(sns.publish(r -> r.topicArn(topic).message("sent")).messageId());
            assertEquals(1, sns.publishBatch(r -> r.topicArn(topic).publishBatchRequestEntries(entry("a")))
                    .successful().size());
        });
    }

    /** The key a topic names by an alias is the one the alias points at when a message is published. */
    @Test
    void aTopicNamedByAnAliasIsCheckedOnTheKeyItResolvesTo() {
        String first = key();
        String second = key();
        String alias = "alias/sns-kms-" + UUID.randomUUID();
        kms.createAlias(r -> r.aliasName(alias).targetKeyId(first));
        String topic = topic(alias);
        asUser(denied("kms:Decrypt", first), sns ->
                assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));

        kms.updateAlias(r -> r.aliasName(alias).targetKeyId(second));

        asUser(denied("kms:Decrypt", first), sns -> sns.publish(r -> r.topicArn(topic).message("sent")));
        asUser(denied("kms:Decrypt", second), sns ->
                assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));
    }

    @Test
    void changingTheTopicsKeyChecksThePublisherOnTheNewKey() {
        String first = key();
        String second = key();
        String topic = topic(first);
        admin.setTopicAttributes(r -> r.topicArn(topic).attributeName("KmsMasterKeyId")
                .attributeValue(second));
        asUser(denied("kms:GenerateDataKey", first), sns -> sns.publish(r -> r.topicArn(topic).message("sent")));
        asUser(denied("kms:GenerateDataKey", second), sns ->
                assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));
    }

    /** KMS refuses a key it cannot use whatever the policies allow, in its own words. */
    @Test
    void aKeyKmsNoLongerUsesRefusesPublishing() {
        String disabled = key();
        String disabledTopic = topic(disabled);
        String doomed = key();
        String doomedTopic = topic(doomed);
        kms.disableKey(r -> r.keyId(disabled));
        kms.scheduleKeyDeletion(r -> r.keyId(doomed).pendingWindowInDays(7));
        asUser(everything(), sns -> {
            assertEquals("KMSDisabled", assertThrows(SnsException.class, () -> sns.publish(
                    r -> r.topicArn(disabledTopic).message("refused"))).awsErrorDetails().errorCode());
            assertEquals("KMSInvalidState", assertThrows(SnsException.class, () -> sns.publish(
                    r -> r.topicArn(doomedTopic).message("refused"))).awsErrorDetails().errorCode());
        });
    }

    /** The requests are made via SNS, the value of kms:ViaService the guide gives for a topic's key. */
    @Test
    void theRequestsAreMadeViaSns() {
        String key = key();
        String topic = topic(key);
        asUser(service(allowed("kms:*", key, equal("kms:ViaService", "sns.us-east-1.amazonaws.com"))), sns ->
                sns.publish(r -> r.topicArn(topic).message("sent")));
        asUser(service(allowed("kms:*", key, equal("kms:ViaService", "sqs.us-east-1.amazonaws.com"))), sns ->
                assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));
    }

    /**
     * The AWS managed key's policy lets every principal of its account use it through SNS, so a topic encrypted with
     * it needs no permission of the caller's own; an explicit Deny overrides the managed key's policy as it does any
     * allow.
     */
    @Test
    void aTopicOnTheAwsManagedKeyNeedsNoKmsPermission() {
        String managed = topic("alias/aws/sns");
        String plain = admin.createTopic(r -> r.name("sns-kms-" + UUID.randomUUID())).topicArn();
        asUser(service(), sns -> {
            for (String topic : List.of(managed, plain)) {
                assertNotNull(sns.publish(r -> r.topicArn(topic).message("sent")).messageId(), topic);
            }
        });
        asUser(denied("kms:*", "*"), sns -> {
            assertDenied(() -> sns.publish(r -> r.topicArn(managed).message("refused")));
            sns.publish(r -> r.topicArn(plain).message("sent"));
        });
    }

    /**
     * A key of another account needs its policy to name the caller's account as well as the caller's own policies to
     * allow it.
     */
    @Test
    void anotherAccountsKeyNeedsItsKeysPolicy() {
        KmsClient keys = owner.client(KmsClient.builder());
        String key = keys.createKey().keyMetadata().arn();
        String topic = topic(key);

        asUser(everything(), sns -> assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));

        keys.putKeyPolicy(r -> r.keyId(key).policy(keyPolicy(owner, account)));

        asUser(everything(), sns -> sns.publish(r -> r.topicArn(topic).message("sent")));
        asUser(denied("kms:GenerateDataKey", key), sns ->
                assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));
        asUser(service(), sns -> assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));
    }

    /** The Query protocol answers in the code the guide's KMS errors have. */
    @Test
    void theQueryProtocolAnswersAKeyRefusalInKmsWords() throws Exception {
        String key = key();
        String topic = topic(key);
        AccessKey user = account.user(denied("kms:Decrypt", key));
        Response refused = SignedRestRequests.query(AwsTestClients.endpoint(),
                AwsRequestSigner.signedAs(user.accessKeyId(), user.secretAccessKey(), "sns"), "Publish", "2010-03-31",
                Map.of("TopicArn", topic, "Message", "refused"));
        assertEquals(400, refused.statusCode(), refused.asString());
        assertThat(refused.asString(), containsString("<Code>KMSAccessDenied</Code>"));
        assertThat(refused.asString(), containsString("kms:Decrypt"));
    }

    /**
     * The requests carry the topic's ARN as the encryption context, which the guide has the key policy condition on
     * through {@code kms:EncryptionContext:aws:sns:topicArn}, and are made through SNS, the service
     * {@code aws:CalledVia} names.
     */
    @Test
    void theRequestsCarryTheTopicsArnAsContextAndSnsAsTheServiceCalledVia() {
        String key = key();
        String topic = topic(key);
        asUser(service(allowed("kms:*", key, equal("kms:EncryptionContext:aws:sns:topicArn", topic))), sns ->
                sns.publish(r -> r.topicArn(topic).message("sent")));
        asUser(service(allowed("kms:*", key, equal("kms:EncryptionContext:aws:sns:topicArn", topic + "-other"))),
                sns -> assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));
        asUser(deniedVia("sns.amazonaws.com"), sns ->
                assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));
        asUser(deniedVia("sqs.amazonaws.com"), sns ->
                sns.publish(r -> r.topicArn(topic).message("sent")));
    }

    private static PublishBatchRequestEntry entry(String id) {
        return PublishBatchRequestEntry.builder().id(id).message("batched").build();
    }

    private static void assertDenied(Runnable call) {
        SnsException refused = assertThrows(SnsException.class, call::run);
        assertEquals("KMSAccessDenied", refused.awsErrorDetails().errorCode());
        assertTrue(refused.getMessage().contains("kms:"), refused.getMessage());
    }

    /** A topic of the account encrypted with {@code keyId}, a key's ARN, ID or alias. */
    private String topic(String keyId) {
        return admin.createTopic(r -> r.name("sns-kms-" + UUID.randomUUID())
                .attributes(Map.of("KmsMasterKeyId", keyId))).topicArn();
    }
}
