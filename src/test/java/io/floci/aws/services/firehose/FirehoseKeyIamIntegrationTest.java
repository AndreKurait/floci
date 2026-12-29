package io.floci.aws.services.firehose;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.KeyCaller;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.firehose.FirehoseClient;
import software.amazon.awssdk.services.firehose.model.DeliveryStreamEncryptionConfiguration;
import software.amazon.awssdk.services.firehose.model.DeliveryStreamEncryptionConfigurationInput;
import software.amazon.awssdk.services.firehose.model.Record;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.KeyCaller.onlyWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A delivery stream encrypted with a customer managed key needs the AWS KMS permissions the developer guide gives
 * (https://docs.aws.amazon.com/firehose/latest/dev/encryption.html#sse-with-direct-put), in the caller's policies and
 * the key's: kms:CreateGrant to turn the encryption on, kms:GenerateDataKey and kms:Decrypt to put records.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class FirehoseKeyIamIntegrationTest {

    private static final String STREAM = "orders";
    private static final String UNUSABLE = "InvalidKMSResourceException";
    /** AWS's answer for a key that allows no grant, which its evaluation suite recorded for both operations. */
    private static final String NO_GRANT = "AccessDenied by KMS while using the CMK. Check the key policy to ensure "
            + "that the KMS grant related apis are allowed. Try again after the key policy has the right permissions.";

    /** The operations the guide requires kms:GenerateDataKey and kms:Decrypt for. */
    enum Put {
        RECORD {
            @Override
            boolean send(FirehoseClient firehose) {
                return firehose.putRecord(request -> request.deliveryStreamName(STREAM).record(record())).encrypted();
            }
        },
        BATCH {
            @Override
            boolean send(FirehoseClient firehose) {
                return firehose.putRecordBatch(request -> request.deliveryStreamName(STREAM).records(record(),
                        record())).encrypted();
            }
        };

        abstract boolean send(FirehoseClient firehose);
    }

    @RegisterExtension
    final KeyCaller user = new KeyCaller("firehose:*", "iam:PassRole");

    private FirehoseClient root;
    private FirehoseClient caller;
    private KmsClient kms;

    @BeforeEach
    void open() {
        root = user.admin(FirehoseClient.builder());
        kms = user.admin(KmsClient.builder());
        caller = user.client(FirehoseClient.builder());
    }

    @AfterEach
    void close() {
        streams().forEach(name -> root.deleteDeliveryStream(request -> request.deliveryStreamName(name)));
    }

    // Catches: a stream made, or its encryption started, under a key its caller may have no grant made on, one that
    // takes the permission for another service's, or a refused request that leaves something behind.
    @ParameterizedTest
    @CsvSource({"true", "false"})
    void turningTheEncryptionOnNeedsTheRightToCreateAGrant(boolean start) {
        String key = user.key();
        if (start) {
            create(root, null);
        }
        user.allow(statement("Allow", List.of("kms:GenerateDataKey", "kms:Decrypt", "kms:DescribeKey"), key));
        assertNoGrant(() -> encrypt(caller, start, key));
        user.allow(onlyWith("kms:CreateGrant", "kms:ViaService", "firehose.us-west-2.amazonaws.com"));
        assertNoGrant(() -> encrypt(caller, start, key));
        assertEquals(start ? "DISABLED null" : "no stream", stored());

        user.allow(onlyWith("kms:CreateGrant", "kms:ViaService", "firehose.us-east-1.amazonaws.com"));
        encrypt(caller, start, key);
        assertEquals("ENABLED " + key, stored());
    }

    // Catches: the key's own policy left out of the decision, for a caller whose policies allow everything on it.
    @Test
    void theKeysPolicyHasToAllowItToo() {
        String key = user.key();
        user.allow(statement("Allow", "kms:*", "*"));
        user.setKeyPolicy(key, """
                {"Effect":"Deny","Principal":{"AWS":"%s"},"Action":["kms:CreateGrant","kms:Decrypt"],"Resource":"*"}"""
                .formatted(user.userArn()));
        assertNoGrant(() -> encrypt(caller, false, key));

        encrypt(root, false, key);
        assertRefused("kms:Decrypt", () -> Put.RECORD.send(caller));
    }

    // Catches: records put into an encrypted stream by who may not use its key, with either of the two permissions
    // missing, or a permission of another service's requests taken for it.
    @ParameterizedTest
    @EnumSource
    void puttingRecordsNeedsBothPermissionsOnTheStreamsKey(Put put) {
        String key = user.key();
        encrypt(root, false, key);
        user.allow(statement("Allow", List.of("kms:Decrypt", "kms:CreateGrant"), key));
        assertRefused("kms:GenerateDataKey", () -> put.send(caller));
        user.allow(statement("Allow", List.of("kms:GenerateDataKey", "kms:CreateGrant"), key));
        assertRefused("kms:Decrypt", () -> put.send(caller));
        List<String> both = List.of("kms:GenerateDataKey", "kms:Decrypt");
        user.allow(statement("Allow", both, user.key()));
        assertRefused("kms:GenerateDataKey", () -> put.send(caller));

        user.allow(statement("Allow", both, key));
        assertTrue(put.send(caller));
    }

    // Catches: a permission limited to an encryption context, which the guide says nothing can be assumed of, that
    // counts as given.
    @Test
    void aPermissionLimitedToAnEncryptionContextIsNotOneForThePut() {
        encrypt(root, false, user.key());
        user.allow(onlyWith(List.of("kms:GenerateDataKey", "kms:Decrypt"),
                "kms:EncryptionContext:aws:firehose:arn", "*"));
        assertRefused("kms:GenerateDataKey", () -> Put.RECORD.send(caller));
    }

    // Catches: a permission on a key asked for where the stream has none of the customer's, or no more.
    @ParameterizedTest
    @EnumSource
    void aStreamWithoutACustomersKeyNeedsNone(Put put) {
        user.allow();
        create(caller, null);
        assertEquals(false, put.send(caller));
        caller.startDeliveryStreamEncryption(request -> request.deliveryStreamName(STREAM));
        assertTrue(put.send(caller));

        encrypt(root, true, user.key());
        assertRefused("kms:GenerateDataKey", () -> put.send(caller));
        caller.stopDeliveryStreamEncryption(request -> request.deliveryStreamName(STREAM));
        assertEquals(false, put.send(caller));
    }

    // Catches: a stream made with a key that AWS KMS does not hold, or with another account's that does not let this
    // one in.
    @Test
    void aKeyThatIsNotThereOrAnotherAccountsIsRefused() {
        user.allow(statement("Allow", "kms:*", "*"));
        String other = TestAccounts.randomId();
        String none = "arn:aws:kms:us-east-1:" + user.account() + ":key/11111111-2222-3333-4444-555555555555";
        assertRefused("Key '" + none + "' does not exist", () -> encrypt(caller, false, none));
        assertNoGrant(() -> encrypt(caller, false, none.replace(user.account(), other)));
        try (KmsClient theirs = AwsTestClients.create(KmsClient.builder(), other, Region.US_EAST_1)) {
            String key = theirs.createKey().keyMetadata().arn();
            assertNoGrant(() -> encrypt(caller, false, key));
            assertEquals("no stream", stored());

            theirs.putKeyPolicy(request -> request.keyId(key).policyName("default").policy(policyOf("""
                    {"Effect":"Allow","Principal":{"AWS":["arn:aws:iam::%s:root","arn:aws:iam::%s:root"]},
                     "Action":"kms:*","Resource":"*"}""".formatted(other, user.account()))));
            encrypt(caller, false, key);
            assertTrue(Put.RECORD.send(caller));
        }
    }

    // Catches: records taken under a key that cannot be used, or refused for good once it can be again.
    @ParameterizedTest
    @EnumSource
    void aDisabledKeyRefusesWhatNeedsIt(Put put) {
        String key = user.key();
        encrypt(root, false, key);
        user.allow(statement("Allow", "kms:*", key));
        kms.disableKey(request -> request.keyId(key));
        assertRefused(key + " is disabled.", () -> put.send(caller));
        assertRefused(key + " is disabled.", () -> encrypt(caller, true, key));

        kms.enableKey(request -> request.keyId(key));
        assertTrue(put.send(caller));
    }

    private static void assertNoGrant(Runnable request) {
        AwsSdkErrors.assertAwsError(UNUSABLE, 400, NO_GRANT, request::run);
    }

    private static void assertRefused(String reason, Runnable request) {
        String message = AwsSdkErrors.assertAwsError(UNUSABLE, 400, request::run).awsErrorDetails().errorMessage();
        assertTrue(message.contains(reason), message);
    }

    /** Has the stream encrypted with {@code key}, one there is or a new one. */
    private void encrypt(FirehoseClient client, boolean start, String key) {
        DeliveryStreamEncryptionConfigurationInput input = DeliveryStreamEncryptionConfigurationInput.builder()
                .keyType("CUSTOMER_MANAGED_CMK").keyARN(key).build();
        if (start) {
            client.startDeliveryStreamEncryption(request -> request.deliveryStreamName(STREAM)
                    .deliveryStreamEncryptionConfigurationInput(input));
        } else {
            create(client, input);
        }
    }

    private void create(FirehoseClient client, DeliveryStreamEncryptionConfigurationInput encryption) {
        client.createDeliveryStream(request -> request.deliveryStreamName(STREAM)
                .deliveryStreamEncryptionConfigurationInput(encryption)
                .extendedS3DestinationConfiguration(s3 -> s3.bucketARN("arn:aws:s3:::delivery")
                        .roleARN("arn:aws:iam::" + user.account() + ":role/delivery")));
    }

    private static Record record() {
        return Record.builder().data(SdkBytes.fromUtf8String("{}")).build();
    }

    private List<String> streams() {
        return root.listDeliveryStreams(request -> { }).deliveryStreamNames();
    }

    private String stored() {
        if (streams().isEmpty()) {
            return "no stream";
        }
        DeliveryStreamEncryptionConfiguration encryption = root.describeDeliveryStream(request -> request
                .deliveryStreamName(STREAM)).deliveryStreamDescription().deliveryStreamEncryptionConfiguration();
        return encryption.statusAsString() + " " + encryption.keyARN();
    }
}
