package io.floci.aws.services.sns;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.PublishBatchRequestEntry;
import software.amazon.awssdk.services.sns.model.SnsException;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import static io.restassured.RestAssured.given;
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
class SnsKmsIamIntegrationTest {

    private static final String ALLOW_ALL = "{\"Effect\":\"Allow\",\"Action\":[\"sns:*\",\"kms:*\"],"
            + "\"Resource\":\"*\"}";
    private static final String ALLOWED = "{\"Version\":\"2012-10-17\",\"Statement\":[" + ALLOW_ALL + "]}";
    private static final String SNS_ONLY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"sns:*\",\"Resource\":\"*\"}]}";

    /** The account holding the key of the cross-account assertions. */
    private static final String OWNER = "000000004814";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iam;

    @Test
    void aGenerateDataKeyDenyOnTheKeyRefusesPublishing() throws Exception {
        String key = key();
        String topic = topic(key);
        asUser(denied("kms:GenerateDataKey", key), sns -> {
            assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused")));
            assertDenied(() -> sns.publishBatch(r -> r.topicArn(topic).publishBatchRequestEntries(entry("a"),
                    entry("b"))));
        });
        asAdmin(sns -> sns.publish(r -> r.topicArn(topic).message("sent")));
    }

    @Test
    void aDecryptDenyOnTheKeyRefusesPublishing() throws Exception {
        String key = key();
        String topic = topic(key);
        asUser(denied("kms:Decrypt", key), sns -> {
            assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused")));
            assertDenied(() -> sns.publishBatch(r -> r.topicArn(topic).publishBatchRequestEntries(entry("a"))));
        });
    }

    @Test
    void aCallerAllowedSnsAloneIsRefusedOnACustomerManagedKey() throws Exception {
        String topic = topic(key());
        asUser(SNS_ONLY, sns -> assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));
    }

    @Test
    void anAllowOnTheKeyLetsTheCallerPublish() throws Exception {
        String key = key();
        String topic = topic(key);
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sns:*\","
                + "\"Resource\":\"*\"},{\"Effect\":\"Allow\",\"Action\":[\"kms:GenerateDataKey\",\"kms:Decrypt\"],"
                + "\"Resource\":\"" + key + "\"}]}";
        asUser(policy, sns -> {
            assertNotNull(sns.publish(r -> r.topicArn(topic).message("sent")).messageId());
            assertEquals(1, sns.publishBatch(r -> r.topicArn(topic).publishBatchRequestEntries(entry("a")))
                    .successful().size());
        });
    }

    /** The key a topic names by an alias is the one the alias points at when a message is published. */
    @Test
    void aTopicNamedByAnAliasIsCheckedOnTheKeyItResolvesTo() throws Exception {
        String first = key();
        String second = key();
        String alias = "alias/sns-kms-" + UUID.randomUUID();
        kms(kms -> kms.createAlias(r -> r.aliasName(alias).targetKeyId(first)));
        String topic = topic(alias);
        asUser(denied("kms:Decrypt", first), sns ->
                assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));

        kms(kms -> kms.updateAlias(r -> r.aliasName(alias).targetKeyId(second)));

        asUser(denied("kms:Decrypt", first), sns -> sns.publish(r -> r.topicArn(topic).message("sent")));
        asUser(denied("kms:Decrypt", second), sns ->
                assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));
    }

    @Test
    void changingTheTopicsKeyChecksThePublisherOnTheNewKey() throws Exception {
        String first = key();
        String second = key();
        String topic = topic(first);
        asAdmin(sns -> sns.setTopicAttributes(r -> r.topicArn(topic).attributeName("KmsMasterKeyId")
                .attributeValue(second)));
        asUser(denied("kms:GenerateDataKey", first), sns -> sns.publish(r -> r.topicArn(topic).message("sent")));
        asUser(denied("kms:GenerateDataKey", second), sns ->
                assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));
    }

    /** KMS refuses a key it cannot use whatever the policies allow, in its own words. */
    @Test
    void aKeyKmsNoLongerUsesRefusesPublishing() throws Exception {
        String disabled = key();
        String disabledTopic = topic(disabled);
        String doomed = key();
        String doomedTopic = topic(doomed);
        kms(kms -> {
            kms.disableKey(r -> r.keyId(disabled));
            kms.scheduleKeyDeletion(r -> r.keyId(doomed).pendingWindowInDays(7));
        });
        asUser(ALLOWED, sns -> {
            assertEquals("KMSDisabled", assertThrows(SnsException.class, () -> sns.publish(
                    r -> r.topicArn(disabledTopic).message("refused"))).awsErrorDetails().errorCode());
            assertEquals("KMSInvalidState", assertThrows(SnsException.class, () -> sns.publish(
                    r -> r.topicArn(doomedTopic).message("refused"))).awsErrorDetails().errorCode());
        });
    }

    /** The requests are made via SNS, the value of kms:ViaService the guide gives for a topic's key. */
    @Test
    void theRequestsAreMadeViaSns() throws Exception {
        String key = key();
        String topic = topic(key);
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sns:*\","
                + "\"Resource\":\"*\"},{\"Effect\":\"Allow\",\"Action\":\"kms:*\",\"Resource\":\"" + key + "\","
                + "\"Condition\":{\"StringEquals\":{\"kms:ViaService\":\"%s\"}}}]}";
        asUser(policy.formatted("sns.us-east-1.amazonaws.com"), sns ->
                sns.publish(r -> r.topicArn(topic).message("sent")));
        asUser(policy.formatted("sqs.us-east-1.amazonaws.com"), sns ->
                assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));
    }

    /**
     * The AWS managed key's policy lets every principal of its account use it through SNS, so a topic encrypted with
     * it needs no permission of the caller's own; an explicit Deny overrides the managed key's policy as it does any
     * allow.
     */
    @Test
    void aTopicOnTheAwsManagedKeyNeedsNoKmsPermission() throws Exception {
        String managed = topic("alias/aws/sns");
        String plain = asAdmin(sns -> sns.createTopic(r -> r.name("sns-kms-" + UUID.randomUUID())).topicArn());
        asUser(SNS_ONLY, sns -> {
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
    void anotherAccountsKeyNeedsItsKeysPolicy() throws Exception {
        AccessKey owner = SignedIamUsers.createUser(iam, cleanup, OWNER,
                "sns-kms-owner-" + UUID.randomUUID().toString().substring(0, 8), "p", ALLOWED);
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), owner.getAccessKeyId(),
                owner.getSecretAccessKey(), Region.US_EAST_1, endpoint)) {
            String key = kms.createKey(r -> r.description("shared")).keyMetadata().arn();
            String topic = topic(key);

            asUser(ALLOWED, sns -> assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));

            kms.putKeyPolicy(r -> r.keyId(key).policy("{\"Version\":\"2012-10-17\",\"Statement\":["
                    + "{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":[\"arn:aws:iam::" + OWNER + ":root\","
                    + "\"arn:aws:iam::000000000000:root\"]},\"Action\":\"kms:*\",\"Resource\":\"*\"}]}"));

            asUser(ALLOWED, sns -> sns.publish(r -> r.topicArn(topic).message("sent")));
            asUser(denied("kms:GenerateDataKey", key), sns ->
                    assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));
            asUser(SNS_ONLY, sns -> assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));
        }
    }

    /** The Query protocol answers in the code the guide's KMS errors have. */
    @Test
    void theQueryProtocolAnswersAKeyRefusalInKmsWords() throws Exception {
        String key = key();
        String topic = topic(key);
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "sns-kms-", "p",
                denied("kms:Decrypt", key))) {
            String form = "Action=Publish&Version=2010-03-31&Message=refused&TopicArn="
                    + URLEncoder.encode(topic, StandardCharsets.UTF_8);
            Response refused = given().headers(user.signer("sns").headersFor("POST", endpoint, Map.of(),
                            form.getBytes(StandardCharsets.UTF_8)))
                    .contentType("application/x-www-form-urlencoded").body(form).post(endpoint);
            assertEquals(400, refused.statusCode(), refused.asString());
            assertThat(refused.asString(), containsString("<Code>KMSAccessDenied</Code>"));
            assertThat(refused.asString(), containsString("kms:Decrypt"));
        }
    }

    /**
     * The requests carry the topic's ARN as the encryption context, which the guide has the key policy condition on
     * through {@code kms:EncryptionContext:aws:sns:topicArn}, and are made through SNS, the service
     * {@code aws:CalledVia} names.
     */
    @Test
    void theRequestsCarryTheTopicsArnAsContextAndSnsAsTheServiceCalledVia() throws Exception {
        String key = key();
        String topic = topic(key);
        asUser(onKeyWhen(key, "Allow", "StringEquals", "kms:EncryptionContext:aws:sns:topicArn", topic), sns ->
                sns.publish(r -> r.topicArn(topic).message("sent")));
        asUser(onKeyWhen(key, "Allow", "StringEquals", "kms:EncryptionContext:aws:sns:topicArn", topic + "-other"),
                sns -> assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));
        asUser(onKeyWhen(key, "Deny", "ForAnyValue:StringEquals", "aws:CalledVia", "sns.amazonaws.com"), sns ->
                assertDenied(() -> sns.publish(r -> r.topicArn(topic).message("refused"))));
        asUser(onKeyWhen(key, "Deny", "ForAnyValue:StringEquals", "aws:CalledVia", "sqs.amazonaws.com"), sns ->
                sns.publish(r -> r.topicArn(topic).message("sent")));
    }

    private static PublishBatchRequestEntry entry(String id) {
        return PublishBatchRequestEntry.builder().id(id).message("batched").build();
    }

    /** A policy allowing every SNS and KMS action, and denying {@code action} on {@code resource}. */
    private static String denied(String action, String resource) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + ALLOW_ALL + ",{\"Effect\":\"Deny\",\"Action\":\""
                + action + "\",\"Resource\":\"" + resource + "\"}]}";
    }

    /**
     * A policy allowing every SNS action, and, on {@code key}, every KMS action when {@code effect} is {@code Allow}
     * or none when it is {@code Deny}, for a request whose {@code conditionKey} satisfies {@code operator}.
     */
    private static String onKeyWhen(String key, String effect, String operator, String conditionKey, String value) {
        String condition = "\"Condition\":{\"" + operator + "\":{\"" + conditionKey + "\":\"" + value + "\"}}";
        String statement = "Allow".equals(effect)
                ? "{\"Effect\":\"Allow\",\"Action\":\"kms:*\",\"Resource\":\"" + key + "\"," + condition + "}"
                : "{\"Effect\":\"Allow\",\"Action\":\"kms:*\",\"Resource\":\"*\"},{\"Effect\":\"Deny\","
                        + "\"Action\":\"kms:*\",\"Resource\":\"" + key + "\"," + condition + "}";
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sns:*\","
                + "\"Resource\":\"*\"}," + statement + "]}";
    }

    private static void assertDenied(Runnable call) {
        SnsException refused = assertThrows(SnsException.class, call::run);
        assertEquals("KMSAccessDenied", refused.awsErrorDetails().errorCode());
        assertTrue(refused.getMessage().contains("kms:"), refused.getMessage());
    }

    private void asUser(String policy, Consumer<SnsClient> body) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "sns-kms-", "p", policy);
                SnsClient client = AwsTestClients.create(SnsClient.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            body.accept(client);
        }
    }

    private <T> T asAdmin(Function<SnsClient, T> body) {
        try (SnsClient admin = AwsTestClients.create(SnsClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            return body.apply(admin);
        }
    }

    private void kms(Consumer<KmsClient> body) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            body.accept(kms);
        }
    }

    private String key() {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            return kms.createKey(r -> r.description("topic key")).keyMetadata().arn();
        }
    }

    /** A topic of the account encrypted with {@code keyId}, a key's ARN, ID or alias. */
    private String topic(String keyId) {
        return asAdmin(sns -> sns.createTopic(r -> r.name("sns-kms-" + UUID.randomUUID())
                .attributes(Map.of("KmsMasterKeyId", keyId))).topicArn());
    }
}
