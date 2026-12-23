package io.floci.aws.services.kinesis;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.EncryptionType;
import software.amazon.awssdk.services.kinesis.model.KinesisException;
import software.amazon.awssdk.services.kinesis.model.KmsAccessDeniedException;
import software.amazon.awssdk.services.kinesis.model.KmsDisabledException;
import software.amazon.awssdk.services.kinesis.model.KmsInvalidStateException;
import software.amazon.awssdk.services.kinesis.model.PutRecordsRequestEntry;
import software.amazon.awssdk.services.kinesis.model.ShardIteratorType;
import software.amazon.awssdk.services.kms.KmsClient;

import java.net.URI;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A put to, or a read of, a Kinesis stream encrypted with a customer managed key is checked for the AWS KMS requests
 * Kinesis makes as the caller on that key, as the Amazon Kinesis Data Streams Developer Guide gives them: a producer
 * needs {@code kms:GenerateDataKey} and a consumer {@code kms:Decrypt}. A stream encrypted with the AWS managed key
 * needs no permission of a caller of its own account.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class KinesisKmsIamIntegrationTest {

    private static final String ALLOW_ALL = "{\"Effect\":\"Allow\",\"Action\":[\"kinesis:*\",\"kms:*\"],"
            + "\"Resource\":\"*\"}";
    private static final String ALLOWED = "{\"Version\":\"2012-10-17\",\"Statement\":[" + ALLOW_ALL + "]}";
    private static final String KINESIS_ONLY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"kinesis:*\",\"Resource\":\"*\"}]}";

    /** The account holding the key of the cross-account assertions. */
    private static final String OWNER = "000000004814";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iam;

    @Test
    void aGenerateDataKeyDenyOnTheKeyRefusesPuttingRecords() throws Exception {
        String key = key();
        String stream = stream(key);
        asUser(denied("kms:GenerateDataKey", key), kinesis -> {
            assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream));
            assertThrows(KmsAccessDeniedException.class, () -> putAll(kinesis, stream));
            assertNotNull(iterator(kinesis, stream));
        });
        asAdminDo(kinesis -> put(kinesis, stream));
    }

    @Test
    void aDecryptDenyOnTheKeyRefusesReadingRecords() throws Exception {
        String key = key();
        String stream = stream(key);
        asAdminDo(kinesis -> put(kinesis, stream));
        asUser(denied("kms:Decrypt", key), kinesis -> {
            String iterator = iterator(kinesis, stream);
            assertThrows(KmsAccessDeniedException.class, () -> kinesis.getRecords(r -> r.shardIterator(iterator)));
            put(kinesis, stream);
        });
    }

    @Test
    void aCallerAllowedKinesisAloneIsRefusedOnACustomerManagedKey() throws Exception {
        String stream = stream(key());
        asUser(KINESIS_ONLY, kinesis -> {
            assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream));
            String iterator = iterator(kinesis, stream);
            assertThrows(KmsAccessDeniedException.class, () -> kinesis.getRecords(r -> r.shardIterator(iterator)));
        });
    }

    @Test
    void anAllowOnTheKeyLetsTheCallerPutAndRead() throws Exception {
        String key = key();
        String stream = stream(key);
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"kinesis:*\","
                + "\"Resource\":\"*\"},{\"Effect\":\"Allow\",\"Action\":[\"kms:GenerateDataKey\",\"kms:Decrypt\"],"
                + "\"Resource\":\"" + key + "\"}]}";
        asUser(policy, kinesis -> {
            put(kinesis, stream);
            putAll(kinesis, stream);
            assertEquals(2, kinesis.getRecords(r -> r.shardIterator(iterator(kinesis, stream))).records().size());
        });
    }

    /** The key a stream names by an alias is the one the alias points at when a record is put. */
    @Test
    void aStreamNamedByAnAliasIsCheckedOnTheKeyItResolvesTo() throws Exception {
        String first = key();
        String second = key();
        String alias = "alias/kinesis-kms-" + UUID.randomUUID();
        kms(kms -> kms.createAlias(r -> r.aliasName(alias).targetKeyId(first)));
        String stream = stream(alias);
        asUser(denied("kms:GenerateDataKey", first), kinesis ->
                assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));

        kms(kms -> kms.updateAlias(r -> r.aliasName(alias).targetKeyId(second)));

        asUser(denied("kms:GenerateDataKey", first), kinesis -> put(kinesis, stream));
        asUser(denied("kms:GenerateDataKey", second), kinesis ->
                assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));
    }

    @Test
    void aStreamNoLongerEncryptedChecksNoKey() throws Exception {
        String key = key();
        String stream = stream(key);
        asUser(denied("kms:*", key), kinesis ->
                assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));

        asAdminDo(kinesis -> kinesis.stopStreamEncryption(r -> r.streamName(stream).encryptionType(EncryptionType.KMS)
                .keyId(key)));

        asUser(denied("kms:*", key), kinesis -> put(kinesis, stream));
    }

    /** KMS refuses a key it cannot use whatever the policies allow, in its own words. */
    @Test
    void aKeyKmsNoLongerUsesRefusesPuttingRecords() throws Exception {
        String disabled = key();
        String disabledStream = stream(disabled);
        String doomed = key();
        String doomedStream = stream(doomed);
        kms(kms -> {
            kms.disableKey(r -> r.keyId(disabled));
            kms.scheduleKeyDeletion(r -> r.keyId(doomed).pendingWindowInDays(7));
        });
        asUser(ALLOWED, kinesis -> {
            assertThrows(KmsDisabledException.class, () -> put(kinesis, disabledStream));
            assertThrows(KmsInvalidStateException.class, () -> put(kinesis, doomedStream));
        });
    }

    /** The requests are made via Kinesis, the value of kms:ViaService the guide gives for a stream's key. */
    @Test
    void theRequestsAreMadeViaKinesis() throws Exception {
        String key = key();
        String stream = stream(key);
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"kinesis:*\","
                + "\"Resource\":\"*\"},{\"Effect\":\"Allow\",\"Action\":\"kms:*\",\"Resource\":\"" + key + "\","
                + "\"Condition\":{\"StringEquals\":{\"kms:ViaService\":\"%s\"}}}]}";
        asUser(policy.formatted("kinesis.us-east-1.amazonaws.com"), kinesis -> put(kinesis, stream));
        asUser(policy.formatted("sqs.us-east-1.amazonaws.com"), kinesis ->
                assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));
    }

    /**
     * The AWS managed key's policy lets every principal of its account use it through Kinesis, so a stream encrypted
     * with it needs no permission of the caller's own; an explicit Deny overrides the managed key's policy as it does
     * any allow.
     */
    @Test
    void aStreamOnTheAwsManagedKeyNeedsNoKmsPermission() throws Exception {
        String managed = stream("alias/aws/kinesis");
        String plain = asAdmin(KinesisKmsIamIntegrationTest::plainStream);
        asUser(KINESIS_ONLY, kinesis -> {
            for (String stream : new String[] {managed, plain}) {
                put(kinesis, stream);
                assertEquals(1, kinesis.getRecords(r -> r.shardIterator(iterator(kinesis, stream))).records().size(),
                        stream);
            }
        });
        asUser(denied("kms:*", "*"), kinesis -> {
            assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, managed));
            put(kinesis, plain);
        });
    }

    /**
     * A key of another account needs its policy to name the caller's account as well as the caller's own policies to
     * allow it.
     */
    @Test
    void anotherAccountsKeyNeedsItsKeysPolicy() throws Exception {
        AccessKey owner = SignedIamUsers.createUser(iam, cleanup, OWNER,
                "kinesis-kms-owner-" + UUID.randomUUID().toString().substring(0, 8), "p", ALLOWED);
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), owner.getAccessKeyId(),
                owner.getSecretAccessKey(), Region.US_EAST_1, endpoint)) {
            String key = kms.createKey(r -> r.description("shared")).keyMetadata().arn();
            String stream = stream(key);

            asUser(ALLOWED, kinesis -> assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));

            kms.putKeyPolicy(r -> r.keyId(key).policy("{\"Version\":\"2012-10-17\",\"Statement\":["
                    + "{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":[\"arn:aws:iam::" + OWNER + ":root\","
                    + "\"arn:aws:iam::000000000000:root\"]},\"Action\":\"kms:*\",\"Resource\":\"*\"}]}"));

            asUser(ALLOWED, kinesis -> put(kinesis, stream));
            asUser(denied("kms:GenerateDataKey", key), kinesis ->
                    assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));
            asUser(KINESIS_ONLY, kinesis ->
                    assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));
        }
    }

    /**
     * The requests carry the stream's ARN as the encryption context, which the guide has the key policy condition on
     * through {@code kms:EncryptionContext:aws:kinesis:arn}, and are made through Kinesis, the service
     * {@code aws:CalledVia} names.
     */
    @Test
    void theRequestsCarryTheStreamsArnAsContextAndKinesisAsTheServiceCalledVia() throws Exception {
        String key = key();
        String stream = stream(key);
        String arn = asAdmin(kinesis -> kinesis.describeStreamSummary(r -> r.streamName(stream))
                .streamDescriptionSummary().streamARN());
        asUser(onKeyWhen(key, "Allow", "StringEquals", "kms:EncryptionContext:aws:kinesis:arn", arn), kinesis ->
                put(kinesis, stream));
        asUser(onKeyWhen(key, "Allow", "StringEquals", "kms:EncryptionContext:aws:kinesis:arn", arn + "-other"),
                kinesis -> assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));
        asUser(onKeyWhen(key, "Deny", "ForAnyValue:StringEquals", "aws:CalledVia", "kinesis.amazonaws.com"),
                kinesis -> assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));
        asUser(onKeyWhen(key, "Deny", "ForAnyValue:StringEquals", "aws:CalledVia", "sqs.amazonaws.com"), kinesis ->
                put(kinesis, stream));
    }

    @Test
    void aRefusalCarriesTheKmsWordsAndTheKinesisErrorCode() throws Exception {
        String key = key();
        String stream = stream(key);
        asUser(denied("kms:GenerateDataKey", key), kinesis -> {
            KinesisException refused = assertThrows(KinesisException.class, () -> put(kinesis, stream));
            assertEquals("KMSAccessDeniedException", refused.awsErrorDetails().errorCode());
            assertEquals(400, refused.statusCode());
            assertTrue(refused.getMessage().contains("kms:GenerateDataKey"), refused.getMessage());
        });
    }

    private static void put(KinesisClient kinesis, String stream) {
        kinesis.putRecord(r -> r.streamName(stream).partitionKey("k").data(SdkBytes.fromUtf8String("sent")));
    }

    private static void putAll(KinesisClient kinesis, String stream) {
        kinesis.putRecords(r -> r.streamName(stream).records(PutRecordsRequestEntry.builder().partitionKey("k")
                .data(SdkBytes.fromUtf8String("batched")).build()));
    }

    private static String iterator(KinesisClient kinesis, String stream) {
        String shard = kinesis.listShards(r -> r.streamName(stream)).shards().get(0).shardId();
        return kinesis.getShardIterator(r -> r.streamName(stream).shardId(shard)
                .shardIteratorType(ShardIteratorType.TRIM_HORIZON)).shardIterator();
    }

    /** A policy allowing every Kinesis and KMS action, and denying {@code action} on {@code resource}. */
    private static String denied(String action, String resource) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + ALLOW_ALL + ",{\"Effect\":\"Deny\",\"Action\":\""
                + action + "\",\"Resource\":\"" + resource + "\"}]}";
    }

    /**
     * A policy allowing every Kinesis action, and, on {@code key}, every KMS action when {@code effect} is
     * {@code Allow} or none when it is {@code Deny}, for a request whose {@code conditionKey} satisfies
     * {@code operator}.
     */
    private static String onKeyWhen(String key, String effect, String operator, String conditionKey, String value) {
        String condition = "\"Condition\":{\"" + operator + "\":{\"" + conditionKey + "\":\"" + value + "\"}}";
        String statement = "Allow".equals(effect)
                ? "{\"Effect\":\"Allow\",\"Action\":\"kms:*\",\"Resource\":\"" + key + "\"," + condition + "}"
                : "{\"Effect\":\"Allow\",\"Action\":\"kms:*\",\"Resource\":\"*\"},{\"Effect\":\"Deny\","
                        + "\"Action\":\"kms:*\",\"Resource\":\"" + key + "\"," + condition + "}";
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"kinesis:*\","
                + "\"Resource\":\"*\"}," + statement + "]}";
    }

    private void asUser(String policy, Consumer<KinesisClient> body) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "kinesis-kms-", "p", policy);
                KinesisClient client = AwsTestClients.create(KinesisClient.builder(), user.accessKeyId(),
                        user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            body.accept(client);
        }
    }

    private <T> T asAdmin(Function<KinesisClient, T> body) {
        try (KinesisClient admin = AwsTestClients.create(KinesisClient.builder(), "test", Region.US_EAST_1,
                endpoint)) {
            return body.apply(admin);
        }
    }

    private void asAdminDo(Consumer<KinesisClient> body) {
        asAdmin(kinesis -> {
            body.accept(kinesis);
            return null;
        });
    }

    private void kms(Consumer<KmsClient> body) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            body.accept(kms);
        }
    }

    private String key() {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            return kms.createKey(r -> r.description("stream key")).keyMetadata().arn();
        }
    }

    private static String plainStream(KinesisClient kinesis) {
        String name = "kinesis-kms-" + UUID.randomUUID();
        kinesis.createStream(r -> r.streamName(name).shardCount(1));
        return name;
    }

    /** A one-shard stream of the account encrypted with {@code keyId}, a key's ARN, ID or alias. */
    private String stream(String keyId) {
        return asAdmin(kinesis -> {
            String name = plainStream(kinesis);
            kinesis.startStreamEncryption(r -> r.streamName(name).encryptionType(EncryptionType.KMS).keyId(keyId));
            return name;
        });
    }
}
