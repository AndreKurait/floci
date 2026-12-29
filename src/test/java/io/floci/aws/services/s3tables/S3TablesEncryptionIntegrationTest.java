package io.floci.aws.services.s3tables;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CopyObjectResponse;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.EncryptionType;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.ServerSideEncryptionByDefault;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.BadRequestException;
import software.amazon.awssdk.services.s3tables.model.EncryptionConfiguration;
import software.amazon.awssdk.services.s3tables.model.NamespaceSummary;
import software.amazon.awssdk.services.s3tables.model.NotFoundException;
import software.amazon.awssdk.services.s3tables.model.OpenTableFormat;
import software.amazon.awssdk.services.s3tables.model.TableSummary;
import software.amazon.awssdk.utils.Md5Utils;

import java.net.URI;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class S3TablesEncryptionIntegrationTest {
    private static final byte[] CUSTOMER_KEY_BYTES = new byte[32];
    private static final String CUSTOMER_KEY = Base64.getEncoder().encodeToString(CUSTOMER_KEY_BYTES);
    private static final String CUSTOMER_KEY_MD5 = Md5Utils.md5AsBase64(CUSTOMER_KEY_BYTES);

    @TestHTTPResource
    URI endpoint;

    @Inject
    S3TablesService tables;

    @ParameterizedTest
    @CsvSource({"us-east-1,aws", "us-gov-west-1,aws-us-gov", "cn-north-1,aws-cn"})
    void sdkReadsDefaultAndConfiguredBucketEncryption(String region, String partition) {
        try (S3TablesClient client = client(region, "111111111111")) {
            assertReadback(client, null, EncryptionConfiguration.builder().sseAlgorithm("AES256").build());
            EncryptionConfiguration aes = EncryptionConfiguration.builder().sseAlgorithm("AES256").build();
            assertReadback(client, aes, aes);
            EncryptionConfiguration kms = underAKey(region, "111111111111");
            assertTrue(kms.kmsKeyArn().startsWith("arn:" + partition + ":kms:" + region + ":"), kms.kmsKeyArn());
            assertReadback(client, kms, kms);
        }
    }

    @Test
    void readsUseTheRequestedAccountRegionAndExactBucketArn() {
        String name = name();
        try (S3TablesClient first = client("us-east-1", "111111111111");
                S3TablesClient second = client("us-east-1", "222222222222");
                S3TablesClient otherRegion = client("us-west-2", "111111111111")) {
            String firstArn = first.createTableBucket(request -> request.name(name)).arn();
            try {
                String secondArn = second.createTableBucket(request -> request.name(name)
                        .encryptionConfiguration(underAKey("us-east-1", "222222222222"))).arn();
                try {
                    assertEquals("AES256", read(first, firstArn).sseAlgorithmAsString());
                    assertEquals("aws:kms", read(second, secondArn).sseAlgorithmAsString());
                    assertThrows(NotFoundException.class, () -> read(first, secondArn));
                    assertThrows(NotFoundException.class, () -> read(second, firstArn));
                    assertThrows(NotFoundException.class, () -> read(otherRegion, firstArn));
                    assertEquals("aws:kms", read(second, secondArn).sseAlgorithmAsString());
                } finally {
                    second.deleteTableBucket(request -> request.tableBucketARN(secondArn));
                }
            } finally {
                first.deleteTableBucket(request -> request.tableBucketARN(firstArn));
            }
        }
    }

    @Test
    void missingAndDeletedBucketsUseModeledErrors() {
        try (S3TablesClient client = client("us-east-1", "test")) {
            String arn = client.createTableBucket(request -> request.name(name())).arn();
            try {
                assertThrows(NotFoundException.class, () -> read(client, arn + "-missing"));
            } finally {
                client.deleteTableBucket(request -> request.tableBucketARN(arn));
            }
            assertThrows(NotFoundException.class, () -> read(client, arn));
        }
    }

    @Test
    void sdkReadsATablesOwnEncryptionOrItsBucketDefault() {
        try (S3TablesClient client = client("us-east-1", "111111111111")) {
            EncryptionConfiguration aes = EncryptionConfiguration.builder().sseAlgorithm("AES256").build();
            EncryptionConfiguration bucketKms = underAKey("us-east-1", "111111111111");
            EncryptionConfiguration tableKms = underAKey("us-east-1", "111111111111");
            String defaultBucket = client.createTableBucket(request -> request.name(name())).arn();
            String kmsBucket = client.createTableBucket(request -> request.name(name())
                    .encryptionConfiguration(bucketKms)).arn();
            try {
                assertEquals(aes, readTable(client, defaultBucket, null));
                assertEquals(bucketKms, readTable(client, kmsBucket, null));
                assertEquals(tableKms, readTable(client, defaultBucket, tableKms));
                assertEquals(aes, readTable(client, kmsBucket, aes));
            } finally {
                deleteBucket(client, defaultBucket);
                deleteBucket(client, kmsBucket);
            }
        }
    }

    @Test
    void tableEncryptionOfAMissingTableOrNamespaceIsNotFound() {
        try (S3TablesClient client = client("us-east-1", "111111111111")) {
            String arn = client.createTableBucket(request -> request.name(name())).arn();
            try {
                client.createNamespace(request -> request.tableBucketARN(arn).namespace("ns"));
                assertThrows(NotFoundException.class, () -> client.getTableEncryption(request ->
                        request.tableBucketARN(arn).namespace("ns").name("missing")));
                assertThrows(NotFoundException.class, () -> client.getTableEncryption(request ->
                        request.tableBucketARN(arn).namespace("missing").name("missing")));
            } finally {
                deleteBucket(client, arn);
            }
        }
    }

    @Test
    void putReplacesBucketEncryptionAndDeleteRestoresTheDefault() {
        try (S3TablesClient client = client("us-east-1", "111111111111")) {
            EncryptionConfiguration aes = EncryptionConfiguration.builder().sseAlgorithm("AES256").build();
            EncryptionConfiguration kms = underAKey("us-east-1", "111111111111");
            String arn = client.createTableBucket(request -> request.name(name())).arn();
            try {
                client.putTableBucketEncryption(request -> request.tableBucketARN(arn).encryptionConfiguration(kms));
                assertEquals(kms, read(client, arn));
                client.putTableBucketEncryption(request -> request.tableBucketARN(arn).encryptionConfiguration(aes));
                assertEquals(aes, read(client, arn));
                client.putTableBucketEncryption(request -> request.tableBucketARN(arn).encryptionConfiguration(kms));
                client.deleteTableBucketEncryption(request -> request.tableBucketARN(arn));
                assertEquals(aes, read(client, arn));
                client.deleteTableBucketEncryption(request -> request.tableBucketARN(arn));
                assertEquals(aes, read(client, arn));
            } finally {
                client.deleteTableBucket(request -> request.tableBucketARN(arn));
            }
        }
    }

    @Test
    void bucketEncryptionChangesApplyToNewTablesOnly() {
        try (S3TablesClient client = client("us-east-1", "111111111111")) {
            EncryptionConfiguration aes = EncryptionConfiguration.builder().sseAlgorithm("AES256").build();
            EncryptionConfiguration kms = underAKey("us-east-1", "111111111111");
            String arn = client.createTableBucket(request -> request.name(name())).arn();
            try {
                String before = createTable(client, arn, null);
                client.putTableBucketEncryption(request -> request.tableBucketARN(arn).encryptionConfiguration(kms));
                String during = createTable(client, arn, null);
                assertEquals(aes, tableEncryption(client, arn, before));
                assertEquals(kms, tableEncryption(client, arn, during));
                client.deleteTableBucketEncryption(request -> request.tableBucketARN(arn));
                String after = createTable(client, arn, null);
                assertEquals(aes, tableEncryption(client, arn, before));
                assertEquals(kms, tableEncryption(client, arn, during));
                assertEquals(aes, tableEncryption(client, arn, after));
            } finally {
                deleteBucket(client, arn);
            }
        }
    }

    @Test
    void writingTheEncryptionOfAMissingBucketIsNotFound() {
        try (S3TablesClient client = client("us-east-1", "111111111111")) {
            String arn = client.createTableBucket(request -> request.name(name())).arn();
            client.deleteTableBucket(request -> request.tableBucketARN(arn));
            assertThrows(NotFoundException.class, () -> client.putTableBucketEncryption(request -> request
                    .tableBucketARN(arn).encryptionConfiguration(config -> config.sseAlgorithm("AES256"))));
            assertThrows(NotFoundException.class, () -> client.deleteTableBucketEncryption(request -> request
                    .tableBucketARN(arn)));
        }
    }

    @Test
    void putWithoutAnEncryptionConfigurationIsABadRequest() {
        try (S3TablesClient client = client("us-east-1", "111111111111")) {
            String arn = client.createTableBucket(request -> request.name(name())).arn();
            try {
                assertThrows(BadRequestException.class, () -> client.putTableBucketEncryption(request -> request
                        .tableBucketARN(arn)));
                assertEquals("AES256", read(client, arn).sseAlgorithmAsString());
            } finally {
                client.deleteTableBucket(request -> request.tableBucketARN(arn));
            }
        }
    }

    // Catches: a file of a table stored without the table's key, or read once AWS KMS no longer decrypts with it, or
    // a table that can't be deleted then.
    @Test
    void theFilesOfATableAreEncryptedWithItsKey() {
        String account = "111111111111";
        try (S3TablesClient client = client("us-east-1", account);
                S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account,
                        Region.US_EAST_1, endpoint);
                KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1, endpoint)) {
            EncryptionConfiguration key = underAKey("us-east-1", account);
            String arn = client.createTableBucket(request -> request.name(name()).encryptionConfiguration(key)).arn();
            try {
                String warehouse = warehouse(client, arn, createTable(client, arn, null));
                s3.putObject(put -> put.bucket(warehouse).key("data/a"), RequestBody.fromString("rows"));
                HeadObjectResponse stored = s3.headObject(head -> head.bucket(warehouse).key("data/a"));
                assertEquals("aws:kms", stored.serverSideEncryptionAsString());
                assertEquals(key.kmsKeyArn(), stored.ssekmsKeyId());
                kms.disableKey(disable -> disable.keyId(key.kmsKeyArn()));
                assertEquals("KMS.DisabledException", assertThrows(S3Exception.class, () -> s3.getObjectAsBytes(get ->
                        get.bucket(warehouse).key("data/a"))).awsErrorDetails().errorCode());
                kms.enableKey(enable -> enable.keyId(key.kmsKeyArn()));
                assertEquals("rows", s3.getObjectAsBytes(get -> get.bucket(warehouse).key("data/a")).asUtf8String());

                String plain = warehouse(client, arn, createTable(client, arn,
                        EncryptionConfiguration.builder().sseAlgorithm("AES256").build()));
                s3.putObject(put -> put.bucket(plain).key("data/a"), RequestBody.fromString("rows"));
                assertEquals("AES256", s3.headObject(head -> head.bucket(plain).key("data/a"))
                        .serverSideEncryptionAsString());
                kms.disableKey(disable -> disable.keyId(key.kmsKeyArn()));
            } finally {
                deleteBucket(client, arn);
            }
        }
    }

    // Catches: a header of the write that takes a file from its table's encryption: S3's API reference says it can't be
    // changed.
    @Test
    void anEncryptionHeaderChangesNothingForAFileOfATable() {
        String account = "111111111111";
        try (S3TablesClient client = client("us-east-1", account);
                S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account,
                        Region.US_EAST_1, endpoint)) {
            EncryptionConfiguration key = underAKey("us-east-1", account);
            String arn = client.createTableBucket(request -> request.name(name())).arn();
            try {
                String keyed = warehouse(client, arn, createTable(client, arn, key));
                String plain = warehouse(client, arn, createTable(client, arn, null));
                String other = underAKey("us-east-1", account).kmsKeyArn();
                for (Map.Entry<String, String> each : Map.of(keyed, "aws:kms " + key.kmsKeyArn(), plain, "AES256 null")
                        .entrySet()) {
                    String warehouse = each.getKey();
                    s3.putObject(put -> put.bucket(warehouse).key("own").serverSideEncryption("AES256"),
                            RequestBody.fromString("rows"));
                    s3.putObject(put -> put.bucket(warehouse).key("default").serverSideEncryption("aws:kms"),
                            RequestBody.fromString("rows"));
                    s3.putObject(put -> put.bucket(warehouse).key("other").serverSideEncryption("aws:kms")
                            .ssekmsKeyId(other), RequestBody.fromString("rows"));
                    s3.copyObject(copy -> copy.sourceBucket(warehouse).sourceKey("own").destinationBucket(warehouse)
                            .destinationKey("copied").serverSideEncryption("AES256"));
                    String upload = s3.createMultipartUpload(create -> create.bucket(warehouse).key("parts")
                            .serverSideEncryption("AES256")).uploadId();
                    String etag = s3.uploadPart(part -> part.bucket(warehouse).key("parts").uploadId(upload)
                            .partNumber(1), RequestBody.fromString("rows")).eTag();
                    s3.completeMultipartUpload(complete -> complete.bucket(warehouse).key("parts").uploadId(upload)
                            .multipartUpload(with -> with.parts(part -> part.partNumber(1).eTag(etag))));
                    for (String file : List.of("own", "default", "other", "copied", "parts")) {
                        HeadObjectResponse stored = s3.headObject(head -> head.bucket(warehouse).key(file));
                        assertEquals(each.getValue(),
                                stored.serverSideEncryptionAsString() + " " + stored.ssekmsKeyId(), file);
                        assertEquals("rows", s3.getObjectAsBytes(get -> get.bucket(warehouse).key(file))
                                .asUtf8String());
                    }
                }
            } finally {
                deleteBucket(client, arn);
            }
        }
    }

    // Catches: a table's files taking the encryption the bucket that holds them is given, or keeping it after that is
    // deleted, or that bucket's own setting refused or not read back.
    @Test
    void theEncryptionOfTheWarehouseBucketChangesNothingForAFileOfATable() {
        String account = "111111111111";
        try (S3TablesClient client = client("us-east-1", account);
                S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account,
                        Region.US_EAST_1, endpoint)) {
            EncryptionConfiguration key = underAKey("us-east-1", account);
            String other = underAKey("us-east-1", account).kmsKeyArn();
            String arn = client.createTableBucket(request -> request.name(name())).arn();
            try {
                String keyed = warehouse(client, arn, createTable(client, arn, key));
                String plain = warehouse(client, arn, createTable(client, arn, null));
                for (Map.Entry<String, String> each : Map.of(keyed, "aws:kms " + key.kmsKeyArn(), plain, "AES256 null")
                        .entrySet()) {
                    String warehouse = each.getKey();
                    for (ServerSideEncryptionByDefault set : List.of(
                            ServerSideEncryptionByDefault.builder().sseAlgorithm("AES256").build(),
                            ServerSideEncryptionByDefault.builder().sseAlgorithm("aws:kms").kmsMasterKeyID(other)
                                    .build())) {
                        s3.putBucketEncryption(put -> put.bucket(warehouse).serverSideEncryptionConfiguration(with ->
                                with.rules(rule -> rule.applyServerSideEncryptionByDefault(set).bucketKeyEnabled(true)
                                        .blockedEncryptionTypes(types -> types.encryptionType(EncryptionType.NONE)))));
                        assertEquals(set, s3.getBucketEncryption(get -> get.bucket(warehouse))
                                .serverSideEncryptionConfiguration().rules().getFirst()
                                .applyServerSideEncryptionByDefault());
                        assertEquals(each.getValue(), encryptionOfNewFiles(s3, warehouse));
                    }
                    s3.deleteBucketEncryption(delete -> delete.bucket(warehouse));
                    assertEquals(each.getValue(), encryptionOfNewFiles(s3, warehouse));
                }
            } finally {
                deleteBucket(client, arn);
            }
        }
    }

    // Catches: a customer-provided key that takes a file from its table's encryption, or has a write, a part or a read
    // refused, or an answer that says the file has it; or a malformed one taken.
    @Test
    void aCustomerProvidedKeyChangesNothingForAFileOfATable() {
        String account = "111111111111";
        try (S3TablesClient client = client("us-east-1", account);
                S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account,
                        Region.US_EAST_1, endpoint)) {
            EncryptionConfiguration key = underAKey("us-east-1", account);
            String arn = client.createTableBucket(request -> request.name(name())).arn();
            try {
                String keyed = warehouse(client, arn, createTable(client, arn, key));
                String plain = warehouse(client, arn, createTable(client, arn, null));
                for (Map.Entry<String, String> each : Map.of(keyed, "aws:kms " + key.kmsKeyArn(), plain, "AES256 null")
                        .entrySet()) {
                    String warehouse = each.getKey();
                    PutObjectResponse put = s3.putObject(file -> file.bucket(warehouse).key("put")
                            .sseCustomerAlgorithm("AES256").sseCustomerKey(CUSTOMER_KEY)
                            .sseCustomerKeyMD5(CUSTOMER_KEY_MD5), RequestBody.fromString("rows"));
                    assertNull(put.sseCustomerAlgorithm());
                    CopyObjectResponse copied = s3.copyObject(copy -> copy.sourceBucket(warehouse).sourceKey("put")
                            .destinationBucket(warehouse).destinationKey("copied").sseCustomerAlgorithm("AES256")
                            .sseCustomerKey(CUSTOMER_KEY).sseCustomerKeyMD5(CUSTOMER_KEY_MD5));
                    assertNull(copied.sseCustomerAlgorithm());
                    CreateMultipartUploadResponse upload = s3.createMultipartUpload(create -> create.bucket(warehouse)
                            .key("parts").sseCustomerAlgorithm("AES256").sseCustomerKey(CUSTOMER_KEY)
                            .sseCustomerKeyMD5(CUSTOMER_KEY_MD5));
                    assertNull(upload.sseCustomerAlgorithm());
                    UploadPartResponse part = s3.uploadPart(one -> one.bucket(warehouse).key("parts")
                            .uploadId(upload.uploadId()).partNumber(1).sseCustomerAlgorithm("AES256")
                            .sseCustomerKey(CUSTOMER_KEY).sseCustomerKeyMD5(CUSTOMER_KEY_MD5),
                            RequestBody.fromString("rows"));
                    assertNull(part.sseCustomerAlgorithm());
                    s3.completeMultipartUpload(complete -> complete.bucket(warehouse).key("parts")
                            .uploadId(upload.uploadId()).multipartUpload(with -> with.parts(one -> one.partNumber(1)
                                    .eTag(part.eTag()))));
                    for (String file : List.of("put", "copied", "parts")) {
                        HeadObjectResponse stored = s3.headObject(head -> head.bucket(warehouse).key(file));
                        assertEquals(each.getValue(),
                                stored.serverSideEncryptionAsString() + " " + stored.ssekmsKeyId(), file);
                        assertEquals("rows", s3.getObjectAsBytes(get -> get.bucket(warehouse).key(file))
                                .asUtf8String());
                        assertEquals("rows", s3.getObjectAsBytes(get -> get.bucket(warehouse).key(file)
                                .sseCustomerAlgorithm("AES256").sseCustomerKey(CUSTOMER_KEY)
                                .sseCustomerKeyMD5(CUSTOMER_KEY_MD5)).asUtf8String());
                    }
                    assertEquals("InvalidDigest", assertThrows(S3Exception.class, () -> s3.putObject(file -> file
                            .bucket(warehouse).key("put").sseCustomerAlgorithm("AES256").sseCustomerKey(CUSTOMER_KEY)
                            .sseCustomerKeyMD5("AAAAAAAAAAAAAAAAAAAAAA=="), RequestBody.fromString("other")))
                            .awsErrorDetails().errorCode());
                }
            } finally {
                deleteBucket(client, arn);
            }
        }
    }

    /** The encryption of a file put into {@code warehouse} and of one uploaded in parts, which is the same. */
    private static String encryptionOfNewFiles(S3Client s3, String warehouse) {
        PutObjectResponse put = s3.putObject(file -> file.bucket(warehouse).key("put"), RequestBody.fromString("rows"));
        CreateMultipartUploadResponse upload = s3.createMultipartUpload(create -> create.bucket(warehouse).key("parts"));
        assertEquals(put.serverSideEncryptionAsString() + " " + put.ssekmsKeyId(),
                upload.serverSideEncryptionAsString() + " " + upload.ssekmsKeyId());
        HeadObjectResponse stored = s3.headObject(head -> head.bucket(warehouse).key("put"));
        assertNotEquals(true, stored.bucketKeyEnabled());
        return stored.serverSideEncryptionAsString() + " " + stored.ssekmsKeyId();
    }

    // Catches: S3 waiting for the table service while it holds a lock of the bucket, which DeleteTable takes while it
    // holds the service: the two would wait for each other.
    @Test
    void aFileIsEncryptedWhileAnotherRequestHoldsTheTables() {
        String account = "111111111111";
        try (S3TablesClient client = client("us-east-1", account);
                S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account,
                        Region.US_EAST_1, endpoint)) {
            String arn = client.createTableBucket(request -> request.name(name())).arn();
            try {
                String warehouse = warehouse(client, arn, createTable(client, arn, underAKey("us-east-1", account)));
                synchronized (ClientProxy.unwrap(tables)) {
                    CompletableFuture.runAsync(() -> {
                        s3.createMultipartUpload(create -> create.bucket(warehouse).key("parts"));
                        s3.putObject(put -> put.bucket(warehouse).key("small"), RequestBody.fromString("rows"));
                    }).orTimeout(30, TimeUnit.SECONDS).join();
                }
                assertEquals("aws:kms", s3.headObject(head -> head.bucket(warehouse).key("small"))
                        .serverSideEncryptionAsString());
            } finally {
                deleteBucket(client, arn);
            }
        }
    }

    private static String warehouse(S3TablesClient client, String bucketArn, String namespace) {
        return client.getTable(request -> request.tableBucketARN(bucketArn).namespace(namespace).name("orders"))
                .warehouseLocation().substring("s3://".length());
    }

    /** The encryption with a new key of the account. */
    private EncryptionConfiguration underAKey(String region, String account) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.of(region), endpoint)) {
            return EncryptionConfiguration.builder().sseAlgorithm("aws:kms")
                    .kmsKeyArn(kms.createKey().keyMetadata().arn()).build();
        }
    }

    private EncryptionConfiguration readTable(S3TablesClient client, String bucketArn,
                                              EncryptionConfiguration configured) {
        return tableEncryption(client, bucketArn, createTable(client, bucketArn, configured));
    }

    private String createTable(S3TablesClient client, String bucketArn, EncryptionConfiguration configured) {
        String namespace = "ns" + UUID.randomUUID().toString().substring(0, 8).replace('-', '_');
        client.createNamespace(request -> request.tableBucketARN(bucketArn).namespace(namespace));
        client.createTable(request -> {
            request.tableBucketARN(bucketArn).namespace(namespace).name("orders").format(OpenTableFormat.ICEBERG);
            if (configured != null) {
                request.encryptionConfiguration(configured);
            }
        });
        return namespace;
    }

    private EncryptionConfiguration tableEncryption(S3TablesClient client, String bucketArn, String namespace) {
        return client.getTableEncryption(request -> request.tableBucketARN(bucketArn).namespace(namespace)
                .name("orders")).encryptionConfiguration();
    }

    private void deleteBucket(S3TablesClient client, String arn) {
        for (NamespaceSummary namespace : client.listNamespaces(request -> request.tableBucketARN(arn)).namespaces()) {
            String name = namespace.namespace().get(0);
            for (TableSummary table : client.listTables(request -> request.tableBucketARN(arn).namespace(name))
                    .tables()) {
                client.deleteTable(request -> request.tableBucketARN(arn).namespace(name).name(table.name()));
            }
            client.deleteNamespace(request -> request.tableBucketARN(arn).namespace(name));
        }
        client.deleteTableBucket(request -> request.tableBucketARN(arn));
    }

    private void assertReadback(S3TablesClient client, EncryptionConfiguration configured,
                               EncryptionConfiguration expected) {
        String arn = client.createTableBucket(request -> {
            request.name(name());
            if (configured != null) {
                request.encryptionConfiguration(configured);
            }
        }).arn();
        try {
            assertEquals(expected, read(client, arn));
        } finally {
            client.deleteTableBucket(request -> request.tableBucketARN(arn));
        }
    }

    private EncryptionConfiguration read(S3TablesClient client, String arn) {
        return client.getTableBucketEncryption(request -> request.tableBucketARN(arn)).encryptionConfiguration();
    }

    private String name() {
        return "encryption-read-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private S3TablesClient client(String region, String account) {
        return AwsTestClients.create(S3TablesClient.builder(), account, Region.of(region), endpoint);
    }
}
