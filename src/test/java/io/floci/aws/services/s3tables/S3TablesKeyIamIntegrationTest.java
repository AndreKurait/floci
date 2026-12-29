package io.floci.aws.services.s3tables;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.EncryptionConfiguration;
import software.amazon.awssdk.services.s3tables.model.OpenTableFormat;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Who has to be allowed the customer managed key of a table bucket and of a table, with IAM enforcement on. The key
 * policy that lets S3 Tables maintain a table is the example of the user guide
 * (https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-kms-permissions.html).
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class S3TablesKeyIamIntegrationTest {

    private static final List<String> MAINTAIN = List.of("kms:GenerateDataKey", "kms:Decrypt");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(710000000000L, 719999999999L));
    private final String user = uniqueName("tables-");
    private final S3TablesClient root = AwsTestClients.create(S3TablesClient.builder(), account, Region.US_EAST_1);
    private final KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
    private S3TablesClient caller;
    private String key;

    @BeforeEach
    void createUserAndKey() {
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port,
                auth(account, "iam"), user);
        caller = AwsTestClients.create(S3TablesClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
        key = kms.createKey().keyMetadata().arn();
    }

    // Catches: a table bucket that takes a key its caller may not even describe, by its create or a later change, or a
    // caller refused who may describe it through S3 Tables.
    @Test
    void whoeverNamesATableBucketsKeyHasToBeAllowedToDescribeIt() {
        String bucket = bucket(root, null);
        userMay(statement("Allow", "s3tables:*", "*"));
        assertUndescribable(() -> bucket(caller, key));
        assertUndescribable(() -> encrypt(caller, bucket));
        userMay(statement("Allow", "s3tables:*", "*"), through("s3vectors"));
        assertUndescribable(() -> encrypt(caller, bucket));
        assertEquals("AES256", algorithm(bucket));
        assertEquals(1, root.listTableBuckets(request -> { }).tableBuckets().size());

        userMay(statement("Allow", "s3tables:*", "*"), through("s3tables"));
        encrypt(caller, bucket);
        assertEquals("aws:kms", algorithm(bucket));
        assertEquals("aws:kms", algorithm(bucket(caller, key)));
        userMay(statement("Allow", "s3tables:*", "*"));
        caller.putTableBucketEncryption(put -> put.tableBucketARN(bucket)
                .encryptionConfiguration(with -> with.sseAlgorithm("AES256")));
        encrypt(root, bucket);
        caller.deleteTableBucketEncryption(delete -> delete.tableBucketARN(bucket));
    }

    // Catches: a table made under a key S3 Tables may not maintain it with, its own or its bucket's: with the default
    // key policy, one of the two actions, or a policy that names another table bucket.
    @Test
    void theKeysPolicyHasToLetS3TablesMaintainATable() {
        String bucket = bucket(root, null);
        String encrypted = bucket(root, key);
        String other = bucket(root, null);
        assertUnmaintainable(() -> table(bucket, "refused", key));
        assertUnmaintainable(() -> table(encrypted, "refused", null));
        keyPolicy(maintenance("\"kms:GenerateDataKey\"", bucket + "/*"));
        assertUnmaintainable(() -> table(bucket, "refused", key));
        keyPolicy(maintenance("\"kms:GenerateDataKey\", \"kms:Decrypt\"", other + "/*"));
        assertUnmaintainable(() -> table(bucket, "refused", key));
        assertEquals(List.of(), root.listTables(list -> list.tableBucketARN(bucket)).tables());
        assertEquals(List.of(), root.listTables(list -> list.tableBucketARN(encrypted)).tables());

        keyPolicy(maintenance("\"kms:GenerateDataKey\", \"kms:Decrypt\"", bucket + "/*"),
                maintenance("\"kms:GenerateDataKey\", \"kms:Decrypt\"", encrypted + "/table/*"));
        table(bucket, "taken", key);
        table(encrypted, "taken", null);
        assertEquals(key, root.getTableEncryption(get -> get.tableBucketARN(encrypted).namespace("sales").name("taken"))
                .encryptionConfiguration().kmsKeyArn());
    }

    /** A new table bucket with a namespace. */
    private String bucket(S3TablesClient client, String kmsKey) {
        String arn = client.createTableBucket(create -> create.name(uniqueName("tables-"))
                .encryptionConfiguration(kmsKey == null ? null : managed(kmsKey))).arn();
        root.createNamespace(create -> create.tableBucketARN(arn).namespace("sales"));
        return arn;
    }

    private void encrypt(S3TablesClient client, String bucket) {
        client.putTableBucketEncryption(put -> put.tableBucketARN(bucket).encryptionConfiguration(managed(key)));
    }

    private void table(String bucket, String name, String kmsKey) {
        root.createTable(create -> create.tableBucketARN(bucket).namespace("sales").name(name)
                .format(OpenTableFormat.ICEBERG).encryptionConfiguration(kmsKey == null ? null : managed(kmsKey)));
    }

    private static EncryptionConfiguration managed(String key) {
        return EncryptionConfiguration.builder().sseAlgorithm("aws:kms").kmsKeyArn(key).build();
    }

    private String algorithm(String bucket) {
        return root.getTableBucketEncryption(get -> get.tableBucketARN(bucket)).encryptionConfiguration()
                .sseAlgorithmAsString();
    }

    private void userMay(String... statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "tables",
                policyOf(String.join(",", statements)));
    }

    /** kms:DescribeKey on the key for the requests {@code service} makes. */
    private String through(String service) {
        return "{\"Effect\": \"Allow\", \"Action\": \"kms:DescribeKey\", \"Resource\": \"" + key + "\", \"Condition\": "
                + "{\"StringEquals\": {\"kms:ViaService\": \"" + service + ".us-east-1.amazonaws.com\"}}}";
    }

    private static String maintenance(String actions, String context) {
        return "{\"Sid\": \"EnableKeyUsage\", \"Effect\": \"Allow\", \"Principal\": {\"Service\": "
                + "\"maintenance.s3tables.amazonaws.com\"}, \"Action\": [" + actions + "], \"Resource\": \"*\", "
                + "\"Condition\": {\"StringLike\": {\"kms:EncryptionContext:aws:s3:arn\": \"" + context + "\"}}}";
    }

    /** Gives the key {@code statements} beside the one for the account's own administrators. */
    private void keyPolicy(String... statements) {
        String administrators = "{\"Effect\": \"Allow\", \"Principal\": {\"AWS\": \"arn:aws:iam::" + account
                + ":root\"}, \"Action\": \"kms:*\", \"Resource\": \"*\"}";
        kms.putKeyPolicy(put -> put.keyId(key).policyName("default").policy("{\"Version\": \"2012-10-17\", "
                + "\"Statement\": [" + administrators + ", " + String.join(", ", statements) + "]}"));
    }

    private void assertUndescribable(Executable request) {
        assertForbidden("User: arn:aws:iam::" + account + ":user/" + user + " is not authorized to perform: "
                + "kms:DescribeKey on this resource because the resource does not exist in this Region, no "
                + "resource-based policies allow access, or a resource-based policy explicitly denies access", request);
    }

    private void assertUnmaintainable(Executable request) {
        assertForbidden("The S3 Tables maintenance service principal maintenance.s3tables.amazonaws.com cannot use the "
                + "KMS key " + key + ". The key has to be enabled, symmetric and in the table bucket's Region, and its "
                + "policy has to allow the principal " + String.join(" and ", MAINTAIN) + ".", request);
    }

    private static void assertForbidden(String message, Executable request) {
        AwsServiceException refused = assertThrows(AwsServiceException.class, request);
        assertEquals("ForbiddenException", refused.awsErrorDetails().errorCode());
        assertEquals(message, refused.awsErrorDetails().errorMessage());
        assertEquals(403, refused.statusCode());
    }
}
