package io.floci.aws.services.firehose;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.firehose.FirehoseClient;
import software.amazon.awssdk.services.firehose.model.CreateDeliveryStreamRequest;
import software.amazon.awssdk.services.firehose.model.DeliveryStreamEncryptionConfiguration;
import software.amazon.awssdk.services.firehose.model.DeliveryStreamEncryptionConfigurationInput;
import software.amazon.awssdk.services.firehose.model.KeyType;
import software.amazon.awssdk.services.firehose.model.Record;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The server-side encryption a delivery stream is created with, and what the answer of a put says of it. */
@QuarkusTest
class FirehoseStreamEncryptionIntegrationTest {

    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/11111111-2222-3333-4444-555555555555";
    private static final String BUCKET = "arn:aws:s3:::delivery";
    private static final String ROLE = "arn:aws:iam::000000000000:role/delivery";

    private final String stream = "encryption-" + UUID.randomUUID();
    private FirehoseClient firehose;

    @BeforeEach
    void open() {
        firehose = AwsTestClients.create(FirehoseClient.builder(), "000000000000", Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        firehose.listDeliveryStreams(request -> request.limit(100)).deliveryStreamNames().stream()
                .filter(stream::equals)
                .forEach(name -> firehose.deleteDeliveryStream(request -> request.deliveryStreamName(name)));
        firehose.close();
    }

    // Catches: a new stream that drops the encryption its request asks for, for any destination.
    @Test
    void aNewStreamHasTheEncryptionItsRequestAsksFor() {
        create(request -> request.deliveryStreamEncryptionConfigurationInput(input(KeyType.CUSTOMER_MANAGED_CMK, KEY)));
        assertEquals("CUSTOMER_MANAGED_CMK " + KEY + " ENABLED", stored());
        firehose.deleteDeliveryStream(request -> request.deliveryStreamName(stream));

        firehose.createDeliveryStream(request -> request.deliveryStreamName(stream)
                .deliveryStreamEncryptionConfigurationInput(input(KeyType.CUSTOMER_MANAGED_CMK, KEY))
                .httpEndpointDestinationConfiguration(http -> http
                        .endpointConfiguration(endpoint -> endpoint.url("https://receiver.example.com/hook"))
                        .s3Configuration(s3 -> s3.bucketARN(BUCKET).roleARN(ROLE))));
        assertEquals("CUSTOMER_MANAGED_CMK " + KEY + " ENABLED", stored());
        firehose.deleteDeliveryStream(request -> request.deliveryStreamName(stream));

        create(request -> { });
        assertEquals("DISABLED", firehose.describeDeliveryStream(request -> request.deliveryStreamName(stream))
                .deliveryStreamDescription().deliveryStreamEncryptionConfiguration().statusAsString());
    }

    // Catches: a stream made without the key its request forgets, or a refusal worded otherwise than AWS's evaluation
    // suite recorded it for both operations
    // (behavioral/firehose/check_create_stream_customer_managed_cmk_without_key_arn_rejected.py and
    // check_start_encryption_invalid_key_type_combo.py).
    @Test
    void aCustomerManagedKeyThatIsNotNamedIsRefused() {
        String refusal = "KeyARN has to be specified when KeyType is CUSTOMER_MANAGED_CMK";
        DeliveryStreamEncryptionConfigurationInput unnamed = input(KeyType.CUSTOMER_MANAGED_CMK, null);
        AwsSdkErrors.assertAwsError("InvalidArgumentException", 400, refusal, () ->
                create(request -> request.deliveryStreamEncryptionConfigurationInput(unnamed)));
        assertEquals(List.of(), firehose.listDeliveryStreams(request -> request.limit(100)).deliveryStreamNames()
                .stream().filter(stream::equals).toList());

        create(request -> { });
        AwsSdkErrors.assertAwsError("InvalidArgumentException", 400, refusal, () ->
                firehose.startDeliveryStreamEncryption(request -> request.deliveryStreamName(stream)
                        .deliveryStreamEncryptionConfigurationInput(unnamed)));
    }

    // Catches: a stream encrypted with a key AWS KMS cannot use, or records taken under one, with IAM enforcement off.
    @Test
    void aKeyThatCannotBeUsedIsRefused() {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "000000000000", Region.US_EAST_1)) {
            String signing = kms.createKey(request -> request.keySpec("RSA_2048").keyUsage("SIGN_VERIFY"))
                    .keyMetadata().arn();
            String key = kms.createKey().keyMetadata().arn();
            kms.disableKey(request -> request.keyId(key));
            for (String unusable : List.of(signing, key)) {
                AwsSdkErrors.assertAwsError("InvalidKMSResourceException", 400, () ->
                        create(request -> request.deliveryStreamEncryptionConfigurationInput(
                                input(KeyType.CUSTOMER_MANAGED_CMK, unusable))));
            }
            kms.enableKey(request -> request.keyId(key));
            create(request -> request.deliveryStreamEncryptionConfigurationInput(
                    input(KeyType.CUSTOMER_MANAGED_CMK, key)));
            assertEquals(List.of(true, true), puts());

            kms.disableKey(request -> request.keyId(key));
            AwsSdkErrors.assertAwsError("InvalidKMSResourceException", 400, key + " is disabled.", this::puts);
            AwsSdkErrors.assertAwsError("InvalidKMSResourceException", 400, () ->
                    firehose.startDeliveryStreamEncryption(request -> request.deliveryStreamName(stream)
                            .deliveryStreamEncryptionConfigurationInput(input(KeyType.CUSTOMER_MANAGED_CMK, signing))));
        }
    }

    // Catches: a put whose answer leaves out whether the stream was encrypted, or goes on saying so after a stop.
    @Test
    void aPutSaysWhetherTheStreamIsEncrypted() {
        create(request -> request.deliveryStreamEncryptionConfigurationInput(input(KeyType.AWS_OWNED_CMK, null)));
        DeliveryStreamEncryptionConfiguration owned = firehose.describeDeliveryStream(request ->
                request.deliveryStreamName(stream)).deliveryStreamDescription().deliveryStreamEncryptionConfiguration();
        assertEquals("AWS_OWNED_CMK", owned.keyTypeAsString());
        assertNull(owned.keyARN());
        assertEquals(List.of(true, true), puts());

        firehose.stopDeliveryStreamEncryption(request -> request.deliveryStreamName(stream));
        assertEquals(List.of(false, false), puts());

        firehose.startDeliveryStreamEncryption(request -> request.deliveryStreamName(stream));
        assertEquals(List.of(true, true), puts());
    }

    private void create(Consumer<CreateDeliveryStreamRequest.Builder> more) {
        firehose.createDeliveryStream(request -> more.accept(request.deliveryStreamName(stream)
                .s3DestinationConfiguration(s3 -> s3.bucketARN(BUCKET).roleARN(ROLE))));
    }

    private static DeliveryStreamEncryptionConfigurationInput input(KeyType type, String key) {
        return DeliveryStreamEncryptionConfigurationInput.builder().keyType(type).keyARN(key).build();
    }

    private String stored() {
        DeliveryStreamEncryptionConfiguration encryption = firehose.describeDeliveryStream(request ->
                request.deliveryStreamName(stream)).deliveryStreamDescription().deliveryStreamEncryptionConfiguration();
        return String.join(" ", encryption.keyTypeAsString(), encryption.keyARN(), encryption.statusAsString());
    }

    /** What a PutRecord and a PutRecordBatch say. */
    private List<Boolean> puts() {
        Record record = Record.builder().data(SdkBytes.fromUtf8String("a record")).build();
        return List.of(firehose.putRecord(request -> request.deliveryStreamName(stream).record(record)).encrypted(),
                firehose.putRecordBatch(request -> request.deliveryStreamName(stream).records(record)).encrypted());
    }
}
