package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.s3.model.CopyObjectOptions;
import io.floci.aws.services.s3.model.MultipartUpload;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class S3DefaultEncryptionStorageTest {

    private static final String BUCKET = "default-encryption-storage";
    private static final byte[] DATA = "stored inventory".getBytes(StandardCharsets.UTF_8);
    private static final String CUSTOMER_KEY = Base64.getEncoder().encodeToString(new byte[32]);
    /** The base64 MD5 of {@link #CUSTOMER_KEY}'s 32 zero bytes. */
    private static final String CUSTOMER_KEY_MD5 = "cLyPS3KoaSFGi/joRB3OUQ==";

    @TempDir
    Path directory;

    @ParameterizedTest
    @MethodSource("streamVariants")
    void objectStreamsReturnPlaintextForEveryVersionForm(String mode, String versionForm, boolean encrypted)
            throws IOException {
        EmulatorConfig config = storageConfig(mode);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn(mode);
        when(access.storageFlushInterval(anyString())).thenReturn(3_600_000L);
        StorageFactory factory = new StorageFactory(config, access);
        try {
            S3Service service = service(factory, config);
            service.createBucket(BUCKET, "us-east-1");
            if (encrypted) {
                String keyArn = new KmsService(factory, new RegionResolver("us-east-1", "000000000000"))
                        .createKey("stream wrapping key", "us-east-1").getArn();
                service.putBucketEncryption(BUCKET, kmsDefault(keyArn));
            }
            if (!"null".equals(versionForm)) {
                service.putBucketVersioning(BUCKET, "Enabled");
            }
            S3Object original = service.putObject(BUCKET, "stream", DATA, "text/plain", Map.of());
            byte[] replacement = "replacement inventory".getBytes(StandardCharsets.UTF_8);
            service.putObject(BUCKET, "stream", replacement, "text/plain", Map.of());
            String versionId = switch (versionForm) {
                case "version" -> original.getVersionId();
                case "null" -> "null";
                default -> null;
            };
            byte[] expected = "version".equals(versionForm) ? DATA : replacement;
            try (InputStream stream = service.openObjectStream(BUCKET, "stream", versionId)) {
                assertArrayEquals(expected, stream.readAllBytes());
            }
        } finally {
            factory.shutdownAll();
        }
    }

    /** What is stored has other bytes than the file then, so the object cannot share it. */
    @Test
    void anObjectFromAFileIsEncryptedUnderTheBucketsDefault() throws IOException {
        EmulatorConfig config = storageConfig("persistent");
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn("persistent");
        when(access.storageFlushInterval(anyString())).thenReturn(3_600_000L);
        StorageFactory factory = new StorageFactory(config, access);
        try {
            S3Service service = service(factory, config);
            String keyArn = new KmsService(factory, new RegionResolver("us-east-1", "000000000000"))
                    .createKey("package wrapping key", "us-east-1").getArn();
            service.createBucket(BUCKET, "us-east-1");
            service.putBucketEncryption(BUCKET, kmsDefault(keyArn));
            Path file = Files.write(directory.resolve("package.zip"), DATA);

            S3Object stored = service.putObjectFromFile(BUCKET, "package", file, "application/zip", Map.of());

            assertEquals("aws:kms", stored.getServerSideEncryption());
            assertEquals(1, Files.getAttribute(file, "unix:nlink"));
            assertArrayEquals(DATA, service.getObject(BUCKET, "package").getData());
        } finally {
            factory.shutdownAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void multipartBodiesKeepTheirCapturedKmsDefaultWhenTheBucketChanges(String mode) throws IOException {
        EmulatorConfig config = storageConfig(mode);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn(mode);
        when(access.storageFlushInterval(anyString())).thenReturn(3_600_000L);
        StorageFactory factory = new StorageFactory(config, access);
        try {
            S3Service service = service(factory, config);
            String keyArn = new KmsService(factory, new RegionResolver("us-east-1", "000000000000"))
                    .createKey("multipart wrapping key", "us-east-1").getArn();
            service.createBucket(BUCKET, "us-east-1");
            service.putBucketEncryption(BUCKET, kmsDefault(keyArn));
            MultipartUpload upload = service.initiateMultipartUpload(BUCKET, "multipart", "text/plain",
                    Map.of(), null, new PutObjectOptions());
            service.uploadPart(BUCKET, "multipart", upload.getUploadId(), 1, DATA);
            service.deleteBucketEncryption(BUCKET);
            S3Object completed = service.completeMultipartUpload(BUCKET, "multipart", upload.getUploadId(),
                    List.of(1), null, null);
            assertEquals("aws:kms", completed.getServerSideEncryption());
            assertEquals(keyArn, completed.getSseKmsKeyId());
            assertNotNull(completed.getKmsEnvelope());
            assertArrayEquals(DATA, service.getObject(BUCKET, "multipart").getData());
            try (InputStream body = service.openObjectStream(BUCKET, "multipart", null)) {
                assertArrayEquals(DATA, body.readAllBytes());
            }
        } finally {
            factory.shutdownAll();
        }
    }

    /**
     * S3 Select's grant reads an object it was authorized for under the key S3 wrapped the object's body with: the key
     * the grant's snapshot records, read as the select reads it ({@link S3Service#objectKmsKey(S3Object)}), is the
     * envelope's, whether the bucket default names the key by its ARN, by an alias, or names none (the AWS managed
     * key). The read's own kms:Decrypt, which the grant's policy would refuse, is not checked again.
     */
    @ParameterizedTest
    @ValueSource(strings = {"arn", "alias", "managed"})
    void aSelectGrantReadsAnObjectUnderTheKeyItsSnapshotRecords(String named) throws IOException {
        EmulatorConfig config = storageConfig("memory");
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn("memory");
        when(access.storageFlushInterval(anyString())).thenReturn(3_600_000L);
        StorageFactory factory = new StorageFactory(config, access);
        try {
            RegionResolver regions = new RegionResolver("us-east-1", "000000000000");
            KmsService kms = new KmsService(factory, regions);
            RequestContext request = new RequestContext();
            IamService iam = mock(IamService.class);
            S3SelectReadGrants grants = mock(S3SelectReadGrants.class);
            IamEnforcementFilter authorization = mock(IamEnforcementFilter.class);
            S3Service service = new S3Service(factory, config, null, null, null, null, null, regions,
                    JacksonConfig.jsonMapper(), null, new S3KmsEncryption(kms, authorization, request, regions, iam,
                    grants,
                    mock(RoleResourceAccessAuthorizer.class), mock(ServiceWriterKeyAccess.class)));
            service.createBucket(BUCKET, "us-east-1");
            String keyArn = kms.createKey("select wrapping key", "us-east-1").getArn();
            kms.createAlias("alias/select-wrapping", keyArn, "us-east-1");
            service.putBucketEncryption(BUCKET, switch (named) {
                case "arn" -> kmsDefault(keyArn);
                case "alias" -> kmsDefault("alias/select-wrapping");
                default -> managedKmsDefault();
            });
            S3Object stored = service.putObject(BUCKET, "rows.csv", DATA, "text/csv", Map.of());
            S3SelectReadGrants.Snapshot snapshot = S3SelectReadGrants.Snapshot.of(stored,
                    service.objectKmsKey(stored));
            assertEquals(stored.getKmsEnvelope().keyArn(), snapshot.kmsKey());

            request.setAccountId("000000000000");
            request.setAccessKeyId("ASIASELECTGRANT");
            when(iam.isPreAuthorizedSession("ASIASELECTGRANT")).thenReturn(true);
            when(grants.snapshot("ASIASELECTGRANT")).thenReturn(Optional.of(snapshot));
            doThrow(new AwsException("AccessDenied", "the grant's policy allows the read alone", 403))
                    .when(authorization).authorizeDelegatedResource(anyString(), anyString(), any());
            try (InputStream body = service.openObjectStream(BUCKET, "rows.csv", null)) {
                assertArrayEquals(DATA, body.readAllBytes());
            }
        } finally {
            factory.shutdownAll();
        }
    }

    private static Stream<Arguments> streamVariants() {
        return Stream.of("memory", "persistent", "hybrid", "wal")
                .flatMap(mode -> Stream.of("current", "null", "version")
                        .flatMap(version -> Stream.of(false, true)
                                .map(encrypted -> Arguments.of(mode, version, encrypted))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void defaultsAndObjectMetadataFollowTheStorageLifetime(String mode) throws IOException {
        EmulatorConfig config = storageConfig(mode);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn(mode);
        when(access.storageFlushInterval(anyString())).thenReturn(3_600_000L);

        StorageFactory first = new StorageFactory(config, access);
        String keyArn;
        try {
            keyArn = new KmsService(first, new RegionResolver("us-east-1", "000000000000"))
                    .createKey("persistent wrapping key", "us-east-1").getArn();
            S3Service service = service(first, config);
            service.createBucket(BUCKET, "us-east-1");
            service.putBucketEncryption(BUCKET, kmsDefault(keyArn));
            S3Object object = service.putObject(BUCKET, "before", DATA, "text/plain", Map.of());
            assertEquals("aws:kms", object.getServerSideEncryption());
            assertEquals(keyArn, object.getSseKmsKeyId());
            assertNotNull(object.getKmsEnvelope());
            if (!"memory".equals(mode)) {
                try (Stream<Path> files = Files.walk(directory.resolve("s3"))) {
                    for (Path file : files.filter(Files::isRegularFile).toList()) {
                        assertFalse(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1)
                                .contains(new String(DATA, StandardCharsets.UTF_8)), "Plaintext body persisted: " + file);
                    }
                }
            }
        } finally {
            first.shutdownAll();
        }

        StorageFactory second = new StorageFactory(config, access);
        try {
            S3Service reopened = service(second, config);
            if ("memory".equals(mode)) {
                assertTrue(reopened.listBuckets().isEmpty());
                return;
            }
            S3Object stored = reopened.getObject(BUCKET, "before");
            assertArrayEquals(DATA, stored.getData());
            assertEquals("aws:kms", stored.getServerSideEncryption());
            assertEquals(keyArn, stored.getSseKmsKeyId());
            assertEquals(keyArn, reopened.putObject(BUCKET, "after", DATA, "text/plain", Map.of()).getSseKmsKeyId());
            reopened.deleteBucketEncryption(BUCKET);
            assertEquals("AES256", reopened.putObject(BUCKET, "reset", DATA, "text/plain", Map.of())
                    .getServerSideEncryption());
            assertEquals(keyArn, reopened.getObject(BUCKET, "before").getSseKmsKeyId());
        } finally {
            second.shutdownAll();
        }
    }

    /**
     * A copy naming a customer-provided key is stored under that key, as AWS stores it: the bucket's SSE-KMS default
     * applies only to a request naming no encryption, so the copy takes no KMS envelope.
     */
    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void copyFromKmsToCustomerKeyIgnoresBucketKmsDefault(String mode) {
        EmulatorConfig config = storageConfig(mode);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn(mode);
        when(access.storageFlushInterval(anyString())).thenReturn(3_600_000L);
        StorageFactory factory = new StorageFactory(config, access);
        try {
            S3Service service = service(factory, config);
            service.createBucket(BUCKET, "us-east-1");
            service.putBucketEncryption(BUCKET, managedKmsDefaultAllowingCustomerKeys());
            service.putObject(BUCKET, "source", DATA, "text/plain", Map.of());
            CopyObjectOptions options = new CopyObjectOptions()
                    .withSseCustomerAlgorithm("AES256")
                    .withSseCustomerKey(CUSTOMER_KEY)
                    .withSseCustomerKeyMd5(CUSTOMER_KEY_MD5);
            S3Object copied = service.copyObject(BUCKET, "source", BUCKET, "copy", options);
            assertNull(copied.getServerSideEncryption());
            assertNull(copied.getKmsEnvelope());
            assertEquals("AES256", copied.getSseCustomerAlgorithm());
            assertArrayEquals(DATA, service.getObject(BUCKET, "copy").getData());
            assertArrayEquals(DATA, service.getObject(BUCKET, "source").getData());
        } finally {
            factory.shutdownAll();
        }
    }

    /** A copy keeps the encryption it selected before reading its source, when the bucket default changes meanwhile. */
    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void copyKeepsEncryptionSelectedBeforeBucketDefaultChanges(String mode) {
        EmulatorConfig config = storageConfig(mode);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn(mode);
        when(access.storageFlushInterval(anyString())).thenReturn(3_600_000L);
        StorageFactory factory = new StorageFactory(config, access);
        try {
            S3Service service = service(factory, config);
            service.createBucket(BUCKET, "us-east-1");
            service.putObject(BUCKET, "source", DATA, "text/plain", Map.of());
            CopyObjectOptions options = spy(new CopyObjectOptions());
            doAnswer(invocation -> {
                service.putBucketEncryption(BUCKET, managedKmsDefault());
                return null;
            }).when(options).getChecksumAlgorithm();
            S3Object copied = service.copyObject(BUCKET, "source", BUCKET, "copy", options);
            assertEquals("AES256", copied.getServerSideEncryption());
            assertNull(copied.getKmsEnvelope());
            assertArrayEquals(DATA, service.getObject(BUCKET, "copy").getData());
            assertEquals("aws:kms", service.putObject(BUCKET, "after", DATA, "text/plain", Map.of())
                    .getServerSideEncryption());
        } finally {
            factory.shutdownAll();
        }
    }

    /**
     * A copy staged under the bucket's SSE-KMS default is stored as SSE-KMS, its envelope kept, when the default is
     * removed between staging the body and storing the object: the staged ciphertext is never published as a
     * plaintext object.
     */
    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void copyStoresTheEncryptionItsBodyWasStagedUnder(String mode) {
        EmulatorConfig config = storageConfig(mode);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn(mode);
        when(access.storageFlushInterval(anyString())).thenReturn(3_600_000L);
        StorageFactory factory = new StorageFactory(config, access);
        try {
            S3Service service = service(factory, config);
            service.createBucket(BUCKET, "us-east-1");
            service.putBucketEncryption(BUCKET, managedKmsDefault());
            service.putObject(BUCKET, "source", DATA, "text/plain", Map.of());
            CopyObjectOptions options = spy(new CopyObjectOptions());
            // Read only once the copy's body is staged, as the object is stored.
            doAnswer(invocation -> {
                service.deleteBucketEncryption(BUCKET);
                return null;
            }).when(options).getIfMatch();
            S3Object copied = service.copyObject(BUCKET, "source", BUCKET, "copy", options);
            assertEquals("aws:kms", copied.getServerSideEncryption());
            assertNotNull(copied.getKmsEnvelope());
            assertArrayEquals(DATA, service.getObject(BUCKET, "copy").getData());
            assertEquals("AES256", service.putObject(BUCKET, "after", DATA, "text/plain", Map.of())
                    .getServerSideEncryption());
        } finally {
            factory.shutdownAll();
        }
    }

    /**
     * A multipart upload begun with a customer-provided key completes under that key, though its bucket defaults to
     * SSE-KMS: the object gets no KMS key and no envelope, and keeps the key's algorithm and MD5.
     */
    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void multipartCustomerKeyOverridesKmsDefaultAtCompletion(String mode) {
        EmulatorConfig config = storageConfig(mode);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn(mode);
        when(access.storageFlushInterval(anyString())).thenReturn(3_600_000L);
        StorageFactory factory = new StorageFactory(config, access);
        try {
            S3Service service = service(factory, config);
            service.createBucket(BUCKET, "us-east-1");
            service.putBucketEncryption(BUCKET, managedKmsDefaultAllowingCustomerKeys());
            MultipartUpload upload = service.initiateMultipartUpload(BUCKET, "multipart", "text/plain",
                    Map.of(), null, new PutObjectOptions()
                            .withSseCustomerAlgorithm("AES256")
                            .withSseCustomerKey(CUSTOMER_KEY)
                            .withSseCustomerKeyMd5(CUSTOMER_KEY_MD5));
            service.uploadPart(BUCKET, "multipart", upload.getUploadId(), 1, DATA,
                    "AES256", CUSTOMER_KEY, CUSTOMER_KEY_MD5);
            S3Object completed = service.completeMultipartUpload(BUCKET, "multipart", upload.getUploadId(),
                    List.of(1), null, null);
            assertNull(completed.getServerSideEncryption());
            assertNull(completed.getSseKmsKeyId());
            assertNull(completed.getKmsEnvelope());
            assertEquals("AES256", completed.getSseCustomerAlgorithm());
            assertEquals(CUSTOMER_KEY_MD5, completed.getSseCustomerKeyMd5());
            S3Object stored = service.getObject(BUCKET, "multipart");
            assertNull(stored.getKmsEnvelope());
            assertArrayEquals(DATA, stored.getData());
        } finally {
            factory.shutdownAll();
        }
    }

    private EmulatorConfig storageConfig(String mode) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        when(config.storage().mode()).thenReturn(mode);
        when(config.storage().services().s3().mode()).thenReturn(Optional.of(mode));
        when(config.storage().wal().compactionIntervalMs()).thenReturn(3_600_000L);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        return config;
    }

    private static String kmsDefault(String keyArn) {
        return """
                <ServerSideEncryptionConfiguration><Rule><ApplyServerSideEncryptionByDefault>
                    <SSEAlgorithm>aws:kms</SSEAlgorithm>
                    <KMSMasterKeyID>%s</KMSMasterKeyID>
                </ApplyServerSideEncryptionByDefault></Rule></ServerSideEncryptionConfiguration>
                """.formatted(keyArn);
    }

    /** A bucket default of SSE-KMS under the account's AWS managed key, which still lets a request name SSE-C. */
    private static String managedKmsDefaultAllowingCustomerKeys() {
        return managedKmsDefault().replace("</Rule>", "<BlockedEncryptionTypes><EncryptionType>NONE</EncryptionType>"
                + "</BlockedEncryptionTypes></Rule>");
    }

    private static String managedKmsDefault() {
        return """
                <ServerSideEncryptionConfiguration><Rule><ApplyServerSideEncryptionByDefault>
                    <SSEAlgorithm>aws:kms</SSEAlgorithm>
                </ApplyServerSideEncryptionByDefault></Rule></ServerSideEncryptionConfiguration>
                """;
    }

    private static S3Service service(StorageFactory factory, EmulatorConfig config) {
        RegionResolver regions = new RegionResolver("us-east-1", "000000000000");
        S3KmsEncryption encryption = new S3KmsEncryption(new KmsService(factory, regions),
                mock(IamEnforcementFilter.class), new RequestContext(), regions, mock(IamService.class), null,
                mock(RoleResourceAccessAuthorizer.class), mock(ServiceWriterKeyAccess.class));
        return new S3Service(factory, config, null, null, null, null, null,
                regions, JacksonConfig.jsonMapper(), null, encryption);
    }
}
