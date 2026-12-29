package io.floci.aws.services.s3tables;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.EncryptionConfiguration;
import software.amazon.awssdk.services.s3tables.model.OpenTableFormat;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The customer managed key of a table bucket or a table with IAM enforcement off: which keys S3 Tables takes. The answers
 * to a key it doesn't take for a table bucket are recorded in AWS's evaluation suite (behavioral/s3tables).
 */
@QuarkusTest
class S3TablesKeyIntegrationTest {

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(700000000000L, 709999999999L));
    private final S3TablesClient tables = AwsTestClients.create(S3TablesClient.builder(), account, Region.US_EAST_1);
    private final KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);

    // Catches: a table bucket or a table that keeps a key S3 Tables was given by anything but a key's ARN, or one the
    // answer says is refused.
    @Test
    void onlyTheArnOfAKeyNamesOne() {
        String bucket = bucket(null);
        String key = kms.createKey().keyMetadata().arn();
        kms.createAlias(create -> create.aliasName("alias/tables").targetKeyId(key));
        for (String name : new String[] {"not-a-valid-kms-key-arn", key.substring(key.indexOf("key/")),
                key.substring(0, key.indexOf("key/")) + "alias/tables", null}) {
            for (Executable request : List.<Executable>of(() -> bucket(managed(name)), () -> encrypt(bucket, name),
                    () -> table(bucket, "refused", managed(name)))) {
                assertRefused(400, "BadRequestException", "The specified KMS key ARN is invalid. Only key ARN format "
                        + "'arn:<partition>:kms:<region>:<account-id>:key/<key-id>' is supported.", request);
            }
        }
        assertKeptNothing(bucket);
    }

    // Catches: a table bucket whose tables would all be under a key that isn't there.
    @Test
    void aKeyThatIsNotThereIsRefused() {
        String bucket = bucket(null);
        String elsewhere;
        try (KmsClient west = AwsTestClients.create(KmsClient.builder(), account, Region.US_WEST_2)) {
            elsewhere = west.createKey().keyMetadata().arn();
        }
        for (String key : List.of("arn:aws:kms:us-east-1:111122223333:key/00000000-0000-0000-0000-000000000000",
                elsewhere)) {
            for (Executable request : List.<Executable>of(() -> bucket(managed(key)), () -> encrypt(bucket, key))) {
                assertRefused(403, "ForbiddenException", "User: arn:aws:iam::" + account + ":root is not authorized to "
                        + "perform: kms:DescribeKey on this resource because the resource does not exist in this "
                        + "Region, no resource-based policies allow access, or a resource-based policy explicitly "
                        + "denies access", request);
            }
            assertUnmaintainable(key, () -> table(bucket, "refused", managed(key)));
        }
        assertKeptNothing(bucket);
    }

    // Catches: a table made under a key AWS KMS encrypts nothing with, its own or its bucket's, or a table bucket
    // refused for one, which DescribeKey answers for.
    @Test
    void aTableNeedsAKeyThatEncrypts() {
        String disabled = kms.createKey().keyMetadata().arn();
        kms.disableKey(disable -> disable.keyId(disabled));
        String leaving = kms.createKey().keyMetadata().arn();
        kms.scheduleKeyDeletion(schedule -> schedule.keyId(leaving).pendingWindowInDays(7));
        String asymmetric = kms.createKey(create -> create.keySpec(KeySpec.RSA_2048)
                .keyUsage(KeyUsageType.ENCRYPT_DECRYPT)).keyMetadata().arn();
        String plain = bucket(null);
        for (String key : List.of(disabled, leaving, asymmetric)) {
            assertUnmaintainable(key, () -> table(plain, "refused", managed(key)));
            String encrypted = bucket(managed(key));
            assertUnmaintainable(key, () -> table(encrypted, "refused", null));
            table(encrypted, "own", EncryptionConfiguration.builder().sseAlgorithm("AES256").build());
        }
        assertKeptNothing(plain);

        kms.enableKey(enable -> enable.keyId(disabled));
        table(plain, "taken", managed(disabled));
        assertEquals(managed(disabled), tables.getTableEncryption(get -> get.tableBucketARN(plain).namespace("sales")
                .name("taken")).encryptionConfiguration());
    }

    /** A new table bucket with a namespace. */
    private String bucket(EncryptionConfiguration encryption) {
        String arn = tables.createTableBucket(create -> create.name(uniqueName("tables-"))
                .encryptionConfiguration(encryption)).arn();
        tables.createNamespace(create -> create.tableBucketARN(arn).namespace("sales"));
        return arn;
    }

    private void encrypt(String bucket, String key) {
        tables.putTableBucketEncryption(put -> put.tableBucketARN(bucket).encryptionConfiguration(managed(key)));
    }

    private void table(String bucket, String name, EncryptionConfiguration encryption) {
        tables.createTable(create -> create.tableBucketARN(bucket).namespace("sales").name(name)
                .format(OpenTableFormat.ICEBERG).encryptionConfiguration(encryption));
    }

    private static EncryptionConfiguration managed(String key) {
        return EncryptionConfiguration.builder().sseAlgorithm("aws:kms").kmsKeyArn(key).build();
    }

    /** {@code bucket}, created without an encryption, has none now either, and no table. */
    private void assertKeptNothing(String bucket) {
        assertEquals("AES256", tables.getTableBucketEncryption(get -> get.tableBucketARN(bucket))
                .encryptionConfiguration().sseAlgorithmAsString());
        assertEquals(List.of(), tables.listTables(list -> list.tableBucketARN(bucket)).tables());
    }

    private static void assertUnmaintainable(String key, Executable request) {
        assertRefused(403, "ForbiddenException", "The S3 Tables maintenance service principal "
                + "maintenance.s3tables.amazonaws.com cannot use the KMS key " + key + ". The key has to be enabled, "
                + "symmetric and in the table bucket's Region, and its policy has to allow the principal "
                + "kms:GenerateDataKey and kms:Decrypt.", request);
    }

    private static void assertRefused(int status, String error, String message, Executable request) {
        AwsServiceException refused = assertThrows(AwsServiceException.class, request);
        assertEquals(error, refused.awsErrorDetails().errorCode());
        assertEquals(message, refused.awsErrorDetails().errorMessage());
        assertEquals(status, refused.statusCode());
    }
}
