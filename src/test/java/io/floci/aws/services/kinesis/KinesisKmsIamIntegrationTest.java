package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.testing.ServiceKeyTestSupport;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.EncryptionType;
import software.amazon.awssdk.services.kinesis.model.KinesisException;
import software.amazon.awssdk.services.kinesis.model.KmsAccessDeniedException;
import software.amazon.awssdk.services.kinesis.model.KmsDisabledException;
import software.amazon.awssdk.services.kinesis.model.KmsInvalidStateException;
import software.amazon.awssdk.services.kinesis.model.PutRecordsRequestEntry;
import software.amazon.awssdk.services.kinesis.model.ShardIteratorType;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.UUID;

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
class KinesisKmsIamIntegrationTest extends ServiceKeyTestSupport<KinesisClient> {

    @Inject
    KinesisService streams;

    KinesisKmsIamIntegrationTest() {
        super(KinesisClient::builder, "kinesis:*");
    }

    @Test
    void aGenerateDataKeyDenyOnTheKeyRefusesPuttingRecords() {
        String key = key();
        String stream = stream(key);
        asUser(denied("kms:GenerateDataKey", key), kinesis -> {
            assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream));
            assertThrows(KmsAccessDeniedException.class, () -> putAll(kinesis, stream));
            assertNotNull(iterator(kinesis, stream));
        });
        put(admin, stream);
    }

    @Test
    void aDecryptDenyOnTheKeyRefusesReadingRecords() {
        String key = key();
        String stream = stream(key);
        put(admin, stream);
        asUser(denied("kms:Decrypt", key), kinesis -> {
            String iterator = iterator(kinesis, stream);
            assertThrows(KmsAccessDeniedException.class, () -> kinesis.getRecords(r -> r.shardIterator(iterator)));
            put(kinesis, stream);
        });
    }

    @Test
    void aCallerAllowedKinesisAloneIsRefusedOnACustomerManagedKey() {
        String stream = stream(key());
        asUser(service(), kinesis -> {
            assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream));
            String iterator = iterator(kinesis, stream);
            assertThrows(KmsAccessDeniedException.class, () -> kinesis.getRecords(r -> r.shardIterator(iterator)));
        });
    }

    @Test
    void anAllowOnTheKeyLetsTheCallerPutAndRead() {
        String key = key();
        String stream = stream(key);
        asUser(service(allowed("kms:GenerateDataKey", key), allowed("kms:Decrypt", key)), kinesis -> {
            put(kinesis, stream);
            putAll(kinesis, stream);
            assertEquals(2, kinesis.getRecords(r -> r.shardIterator(iterator(kinesis, stream))).records().size());
        });
    }

    /** The key a stream names by an alias is the one the alias points at when a record is put. */
    @Test
    void aStreamNamedByAnAliasIsCheckedOnTheKeyItResolvesTo() {
        String first = key();
        String second = key();
        String alias = "alias/kinesis-kms-" + UUID.randomUUID();
        kms.createAlias(r -> r.aliasName(alias).targetKeyId(first));
        String stream = stream(alias);
        asUser(denied("kms:GenerateDataKey", first), kinesis ->
                assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));

        kms.updateAlias(r -> r.aliasName(alias).targetKeyId(second));

        asUser(denied("kms:GenerateDataKey", first), kinesis -> put(kinesis, stream));
        asUser(denied("kms:GenerateDataKey", second), kinesis ->
                assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));
    }

    @Test
    void aStreamNoLongerEncryptedChecksNoKey() {
        String key = key();
        String stream = stream(key);
        asUser(denied("kms:*", key), kinesis ->
                assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));

        admin.stopStreamEncryption(r -> r.streamName(stream).encryptionType(EncryptionType.KMS)
                .keyId(key));

        asUser(denied("kms:*", key), kinesis -> put(kinesis, stream));
    }

    /** KMS refuses a key it cannot use whatever the policies allow, in its own words. */
    @Test
    void aKeyKmsNoLongerUsesRefusesPuttingRecords() {
        String disabled = key();
        String disabledStream = stream(disabled);
        String doomed = key();
        String doomedStream = stream(doomed);
        kms.disableKey(r -> r.keyId(disabled));
        kms.scheduleKeyDeletion(r -> r.keyId(doomed).pendingWindowInDays(7));
        asUser(everything(), kinesis -> {
            assertThrows(KmsDisabledException.class, () -> put(kinesis, disabledStream));
            assertThrows(KmsInvalidStateException.class, () -> put(kinesis, doomedStream));
        });
    }

    /** The requests are made via Kinesis, the value of kms:ViaService the guide gives for a stream's key. */
    @Test
    void theRequestsAreMadeViaKinesis() {
        String key = key();
        String stream = stream(key);
        asUser(service(allowed("kms:*", key, equal("kms:ViaService", "kinesis.us-east-1.amazonaws.com"))),
                kinesis -> put(kinesis, stream));
        asUser(service(allowed("kms:*", key, equal("kms:ViaService", "sqs.us-east-1.amazonaws.com"))), kinesis ->
                assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));
    }

    /**
     * The AWS managed key's policy lets every principal of its account use it through Kinesis, so a stream encrypted
     * with it needs no permission of the caller's own; an explicit Deny overrides the managed key's policy as it does
     * any allow.
     */
    @Test
    void aStreamOnTheAwsManagedKeyNeedsNoKmsPermission() {
        String managed = stream("alias/aws/kinesis");
        String plain = plainStream();
        asUser(service(), kinesis -> {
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
    void anotherAccountsKeyNeedsItsKeysPolicy() {
        KmsClient keys = owner.client(KmsClient.builder());
        String key = keys.createKey().keyMetadata().arn();
        String stream = plainStream();
        // StartStreamEncryption is an action on the key too, which would ask for more than the puts do.
        RequestScopes.runAs(account.id(), "us-east-1",
                () -> streams.startStreamEncryption(stream, "KMS", key, "us-east-1"));

        asUser(everything(), kinesis -> assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));

        keys.putKeyPolicy(r -> r.keyId(key).policy(keyPolicy(owner, account)));

        asUser(everything(), kinesis -> put(kinesis, stream));
        asUser(denied("kms:GenerateDataKey", key), kinesis ->
                assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));
        asUser(service(), kinesis ->
                assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));
    }

    /**
     * The requests carry the stream's ARN as the encryption context, which the guide has the key policy condition on
     * through {@code kms:EncryptionContext:aws:kinesis:arn}, and are made through Kinesis, the service
     * {@code aws:CalledVia} names.
     */
    @Test
    void theRequestsCarryTheStreamsArnAsContextAndKinesisAsTheServiceCalledVia() {
        String key = key();
        String stream = stream(key);
        String arn = admin.describeStreamSummary(r -> r.streamName(stream))
                .streamDescriptionSummary().streamARN();
        asUser(service(allowed("kms:*", key, equal("kms:EncryptionContext:aws:kinesis:arn", arn))), kinesis ->
                put(kinesis, stream));
        asUser(service(allowed("kms:*", key, equal("kms:EncryptionContext:aws:kinesis:arn", arn + "-other"))),
                kinesis -> assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));
        asUser(deniedVia("kinesis.amazonaws.com"),
                kinesis -> assertThrows(KmsAccessDeniedException.class, () -> put(kinesis, stream)));
        asUser(deniedVia("sqs.amazonaws.com"), kinesis ->
                put(kinesis, stream));
    }

    @Test
    void aRefusalCarriesTheKmsWordsAndTheKinesisErrorCode() {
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

    private String plainStream() {
        String name = "kinesis-kms-" + UUID.randomUUID();
        admin.createStream(r -> r.streamName(name).shardCount(1));
        return name;
    }

    /** A one-shard stream of the account encrypted with {@code keyId}, a key's ARN, ID or alias. */
    private String stream(String keyId) {
        String name = plainStream();
        admin.startStreamEncryption(r -> r.streamName(name).encryptionType(EncryptionType.KMS).keyId(keyId));
        return name;
    }
}
