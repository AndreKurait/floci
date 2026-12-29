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
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.ServerSideEncryptionByDefault;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.EncryptionConfiguration;
import software.amazon.awssdk.services.s3tables.model.GetTableResponse;
import software.amazon.awssdk.services.s3tables.model.OpenTableFormat;
import software.amazon.awssdk.utils.Md5Utils;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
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
    /** A Region whose buckets take a customer-provided key without having to be told so. */
    private static final Region OPEN_TO_CUSTOMER_KEYS = Region.ME_SOUTH_1;
    private static final byte[] CUSTOMER_KEY_BYTES = new byte[32];
    private static final String CUSTOMER_KEY = Base64.getEncoder().encodeToString(CUSTOMER_KEY_BYTES);
    private static final String CUSTOMER_KEY_MD5 = Md5Utils.md5AsBase64(CUSTOMER_KEY_BYTES);

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(710000000000L, 719999999999L));
    private final String user = uniqueName("tables-");
    private final S3TablesClient root = AwsTestClients.create(S3TablesClient.builder(), account, Region.US_EAST_1);
    private final KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
    private S3TablesClient caller;
    private S3Client files;
    private String accessKey;
    private String secretKey;
    private String key;

    @BeforeEach
    void createUserAndKey() {
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port,
                auth(account, "iam"), user);
        caller = AwsTestClients.create(S3TablesClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
        files = AwsTestClients.create(S3Client.builder().forcePathStyle(true), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
        accessKey = credentials.accessKeyId();
        secretKey = credentials.secretAccessKey();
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

    // Catches: a table's files read or written with the right to the table alone, through S3 or the Iceberg endpoint,
    // or a right to the key that names the table, as the guide's key policy does, that doesn't open them, or the key a
    // write names, which has no effect, asked for in its place.
    @Test
    void whoeverReadsOrWritesATablesFilesHasToBeAllowedItsKey() {
        String bucket = bucket(root, null);
        keyPolicy(maintenance("\"kms:GenerateDataKey\", \"kms:Decrypt\"", bucket + "/*"));
        userMay(statement("Allow", "s3tables:*", "*"));
        GetTableResponse table = tableWithASchema(bucket, "orders", key);
        String warehouse = table.warehouseLocation().substring("s3://".length());
        String metadata = table.metadataLocation().substring(table.warehouseLocation().length() + 1);
        assertNoRight("kms:GenerateDataKey", () -> write(warehouse));
        assertNoRight("kms:GenerateDataKey", () -> files.putObject(put -> put.bucket(warehouse).key("data/own")
                .serverSideEncryption("AES256"), RequestBody.fromString("rows")));
        assertNoRight("kms:GenerateDataKey", () -> files.createMultipartUpload(create -> create.bucket(warehouse)
                .key("data/own").serverSideEncryption("AES256")));
        assertNoRight("kms:Decrypt", () -> read(warehouse, metadata));
        assertEquals(403, load(bucket, "orders"));

        userMay(statement("Allow", "s3tables:*", "*"), within("kms:*", bucket + "/table/other/*"));
        assertNoRight("kms:GenerateDataKey", () -> write(warehouse));
        assertNoRight("kms:Decrypt", () -> read(warehouse, metadata));
        userMay(statement("Allow", "s3tables:*", "*"), within("kms:GenerateDataKey", table.tableARN() + "/*"));
        write(warehouse);
        String named = kms.createKey().keyMetadata().arn();
        files.putObject(put -> put.bucket(warehouse).key("data/named").serverSideEncryption("aws:kms")
                .ssekmsKeyId(named), RequestBody.fromString("rows"));
        assertEquals(key, AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, Region.US_EAST_1)
                .headObject(head -> head.bucket(warehouse).key("data/named")).ssekmsKeyId());
        assertNoRight("kms:Decrypt", () -> read(warehouse, "data/part-0.parquet"));
        userMay(statement("Allow", "s3tables:*", "*"), within("kms:Decrypt", bucket + "/*"));
        assertEquals("rows", read(warehouse, "data/part-0.parquet"));
        assertThat(read(warehouse, metadata), containsString("\"format-version\""));
        assertEquals(200, load(bucket, "orders"));
        assertNoRight("kms:GenerateDataKey", () -> write(warehouse));

        userMay(statement("Allow", "s3tables:*", "*"));
        String open = tableWithASchema(bucket, "open", null).warehouseLocation().substring("s3://".length());
        write(open);
        assertEquals("rows", read(open, "data/part-0.parquet"));
        assertEquals(200, load(bucket, "open"));
    }

    // Catches: a file of a table with a key written without the right to that key because the bucket that holds it has
    // another encryption, or the write asks for one of two layers, or a file of a table without one asking for a key.
    @Test
    void noOtherEncryptionStandsInForTheTablesKey() {
        String bucket = bucket(root, null);
        keyPolicy(maintenance("\"kms:GenerateDataKey\", \"kms:Decrypt\"", bucket + "/*"));
        table(bucket, "orders", key);
        table(bucket, "open", null);
        String warehouse = warehouse(root, bucket, "orders");
        String open = warehouse(root, bucket, "open");
        String other = kms.createKey().keyMetadata().arn();
        S3Client owner = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, Region.US_EAST_1);
        List<ServerSideEncryptionByDefault> settings = List.of(
                ServerSideEncryptionByDefault.builder().sseAlgorithm("AES256").build(),
                ServerSideEncryptionByDefault.builder().sseAlgorithm("aws:kms").kmsMasterKeyID(other).build());
        for (ServerSideEncryptionByDefault set : settings) {
            for (String each : List.of(warehouse, open)) {
                owner.putBucketEncryption(put -> put.bucket(each).serverSideEncryptionConfiguration(with -> with
                        .rules(rule -> rule.applyServerSideEncryptionByDefault(set))));
            }
            userMay(statement("Allow", "s3tables:*", "*"), statement("Allow", "kms:*", other));
            assertNoRight("kms:GenerateDataKey", () -> write(warehouse));
            assertNoRight("kms:GenerateDataKey", () -> files.createMultipartUpload(create -> create.bucket(warehouse)
                    .key("data/parts")));
            userMay(statement("Allow", "s3tables:*", "*"));
            write(open);
            assertEquals("rows", read(open, "data/part-0.parquet"));
        }
        owner.deleteBucketEncryption(delete -> delete.bucket(warehouse));
        assertNoRight("kms:GenerateDataKey", () -> write(warehouse));
        assertNoRight("kms:GenerateDataKey", () -> layered(warehouse, other));

        userMay(statement("Allow", "s3tables:*", "*"), within("kms:GenerateDataKey", bucket + "/*"));
        layered(warehouse, other);
        layered(open, other);
        HeadObjectResponse stored = owner.headObject(head -> head.bucket(warehouse).key("data/layered"));
        assertEquals("aws:kms " + key, stored.serverSideEncryptionAsString() + " " + stored.ssekmsKeyId());
        assertEquals("AES256", owner.headObject(head -> head.bucket(open).key("data/layered"))
                .serverSideEncryptionAsString());
        assertNoRight("kms:Decrypt", () -> read(warehouse, "data/layered"));
    }

    // Catches: a table's files opened by a key of the caller's own beside the right to the table's key, or refused where
    // S3 takes such a key.
    @Test
    void aCustomerProvidedKeyNeedsTheTablesKeyToo() {
        S3TablesClient tables = AwsTestClients.create(S3TablesClient.builder(), account, OPEN_TO_CUSTOMER_KEYS);
        S3Client owner = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account,
                OPEN_TO_CUSTOMER_KEYS);
        S3Client user = AwsTestClients.create(S3Client.builder().forcePathStyle(true), accessKey, secretKey,
                OPEN_TO_CUSTOMER_KEYS);
        KmsClient regional = AwsTestClients.create(KmsClient.builder(), account, OPEN_TO_CUSTOMER_KEYS);
        key = regional.createKey().keyMetadata().arn();
        String bucket = bucket(tables, null);
        keyPolicy(regional, maintenance("\"kms:GenerateDataKey\", \"kms:Decrypt\"", bucket + "/*"));
        for (String name : List.of("orders", "open")) {
            tables.createTable(create -> create.tableBucketARN(bucket).namespace("sales").name(name)
                    .format(OpenTableFormat.ICEBERG).encryptionConfiguration("open".equals(name) ? null : managed(key)));
        }
        String warehouse = warehouse(tables, bucket, "orders");
        String open = warehouse(tables, bucket, "open");
        customerPut(owner, warehouse);
        String upload = customerUpload(owner, warehouse);

        userMay(statement("Allow", "s3tables:*", "*"));
        assertNoRight("kms:GenerateDataKey", () -> customerPut(user, warehouse));
        assertNoRight("kms:GenerateDataKey", () -> customerUpload(user, warehouse));
        assertEquals("AccessDenied", assertThrows(S3Exception.class, () -> customerPart(user, warehouse, upload))
                .awsErrorDetails().errorCode());
        assertNoRight("kms:Decrypt", () -> customerGet(user, warehouse));
        assertEquals(403, assertThrows(S3Exception.class, () -> user.headObject(head -> head.bucket(warehouse)
                .key("customer").sseCustomerAlgorithm("AES256").sseCustomerKey(CUSTOMER_KEY)
                .sseCustomerKeyMD5(CUSTOMER_KEY_MD5))).statusCode());
        customerPut(user, open);
        assertEquals("rows", customerGet(user, open));

        userMay(statement("Allow", "s3tables:*", "*"), within("kms:*", bucket + "/*"));
        customerPut(user, warehouse);
        customerPart(user, warehouse, customerUpload(user, warehouse));
        assertEquals("rows", customerGet(user, warehouse));
    }

    private static void customerPut(S3Client client, String warehouse) {
        client.putObject(put -> put.bucket(warehouse).key("customer").sseCustomerAlgorithm("AES256")
                .sseCustomerKey(CUSTOMER_KEY).sseCustomerKeyMD5(CUSTOMER_KEY_MD5), RequestBody.fromString("rows"));
    }

    private static String customerGet(S3Client client, String warehouse) {
        return client.getObjectAsBytes(get -> get.bucket(warehouse).key("customer").sseCustomerAlgorithm("AES256")
                .sseCustomerKey(CUSTOMER_KEY).sseCustomerKeyMD5(CUSTOMER_KEY_MD5)).asUtf8String();
    }

    private static String customerUpload(S3Client client, String warehouse) {
        return client.createMultipartUpload(create -> create.bucket(warehouse).key("parts")
                .sseCustomerAlgorithm("AES256").sseCustomerKey(CUSTOMER_KEY).sseCustomerKeyMD5(CUSTOMER_KEY_MD5))
                .uploadId();
    }

    private static void customerPart(S3Client client, String warehouse, String upload) {
        client.uploadPart(part -> part.bucket(warehouse).key("parts").uploadId(upload).partNumber(1)
                .sseCustomerAlgorithm("AES256").sseCustomerKey(CUSTOMER_KEY).sseCustomerKeyMD5(CUSTOMER_KEY_MD5),
                RequestBody.fromString("rows"));
    }

    private void layered(String warehouse, String kmsKey) {
        files.putObject(put -> put.bucket(warehouse).key("data/layered").serverSideEncryption("aws:kms:dsse")
                .ssekmsKeyId(kmsKey), RequestBody.fromString("rows"));
    }

    private static String warehouse(S3TablesClient client, String bucket, String name) {
        return client.getTable(get -> get.tableBucketARN(bucket).namespace("sales").name(name)).warehouseLocation()
                .substring("s3://".length());
    }

    /** A table the user makes, whose first metadata file S3 Tables writes. */
    private GetTableResponse tableWithASchema(String bucket, String name, String kmsKey) {
        caller.createTable(create -> create.tableBucketARN(bucket).namespace("sales").name(name)
                .format(OpenTableFormat.ICEBERG).encryptionConfiguration(kmsKey == null ? null : managed(kmsKey))
                .metadata(with -> with.iceberg(iceberg -> iceberg.schema(schema -> schema
                        .fields(field -> field.name("id").type("long"))))));
        return caller.getTable(get -> get.tableBucketARN(bucket).namespace("sales").name(name));
    }

    private void write(String warehouse) {
        files.putObject(put -> put.bucket(warehouse).key("data/part-0.parquet"), RequestBody.fromString("rows"));
    }

    private String read(String warehouse, String file) {
        return files.getObjectAsBytes(get -> get.bucket(warehouse).key(file)).asUtf8String();
    }

    /** The status the Iceberg endpoint's LoadTable answers the user with. */
    private int load(String bucket, String name) {
        return given().urlEncodingEnabled(false).header("Authorization", auth(accessKey, "s3tables"))
                .get("/iceberg/v1/" + URLEncoder.encode(bucket, StandardCharsets.UTF_8) + "/namespaces/sales/tables/"
                        + name).statusCode();
    }

    private void assertNoRight(String action, Executable request) {
        AwsServiceException refused = assertThrows(AwsServiceException.class, request);
        assertEquals("AccessDenied", refused.awsErrorDetails().errorCode());
        assertThat(refused.awsErrorDetails().errorMessage(), containsString(action));
    }

    /** {@code action} on the key for what S3 encrypts under {@code place}. */
    private String within(String action, String place) {
        return "{\"Effect\": \"Allow\", \"Action\": \"" + action + "\", \"Resource\": \"" + key
                + "\", \"Condition\": {\"StringLike\": {\"kms:EncryptionContext:aws:s3:arn\": \"" + place + "\"}}}";
    }

    /** A new table bucket with a namespace. */
    private String bucket(S3TablesClient client, String kmsKey) {
        String arn = client.createTableBucket(create -> create.name(uniqueName("tables-"))
                .encryptionConfiguration(kmsKey == null ? null : managed(kmsKey))).arn();
        (OPEN_TO_CUSTOMER_KEYS.equals(client.serviceClientConfiguration().region()) ? client : root)
                .createNamespace(create -> create.tableBucketARN(arn).namespace("sales"));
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
        keyPolicy(kms, statements);
    }

    private void keyPolicy(KmsClient client, String... statements) {
        String administrators = "{\"Effect\": \"Allow\", \"Principal\": {\"AWS\": \"arn:aws:iam::" + account
                + ":root\"}, \"Action\": \"kms:*\", \"Resource\": \"*\"}";
        client.putKeyPolicy(put -> put.keyId(key).policyName("default").policy("{\"Version\": \"2012-10-17\", "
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
