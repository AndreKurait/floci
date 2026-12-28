package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.iam.model.SessionCreds;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.lambda.launcher.LambdaExecutionRoleCredentials;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Under IAM enforcement a service lists, reads and writes a customer's S3 objects as the role it was given, which has
 * to trust the service for the resource it works for and to allow the very bucket, prefix, object and version; and,
 * for a workload that has a session of its role, as that session, with the session policies it is scoped by.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ServiceRoleS3AccessIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String SERVICE = "sagemaker.amazonaws.com";
    private static final byte[] FIRST = "first".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SECOND = "second".getBytes(StandardCharsets.UTF_8);

    @Inject
    ServiceRoleS3Access access;

    @Inject
    IamService iam;

    @Inject
    S3Service s3;

    @Inject
    KmsService kms;

    @Inject
    LambdaExecutionRoleCredentials credentials;

    private final String name = "service-role-s3-" + System.nanoTime();
    private final String bucketArn = "arn:aws:s3:::" + name;
    private final String jobArn = "arn:aws:sagemaker:" + REGION + ":" + ACCOUNT + ":training-job/" + name;
    private final ServiceRole role =
            new ServiceRole("arn:aws:iam::" + ACCOUNT + ":role/" + name, ACCOUNT, SERVICE, jobArn);
    private String firstVersion;
    private int sessions;

    @BeforeEach
    void setUp() {
        s3.createBucket(name, REGION);
        s3.putBucketVersioning(name, "Enabled");
        firstVersion = s3.putObject(name, "input/data", FIRST, "text/plain", Map.of()).getVersionId();
        s3.putObject(name, "input/data", SECOND, "text/plain", Map.of());
        iam.createRole(name, "/", trust(SERVICE, jobArn), null, 0, null);
        allow("s3:*", "arn:aws:s3:::none/*", "{}");
    }

    @AfterEach
    void cleanUp() {
        iam.listRolePolicies(name).forEach(policy -> iam.deleteRolePolicy(name, policy));
        iam.deleteRole(name);
    }

    @Test
    void anObjectIsReadOnlyByARoleAllowedToReadItAndThatVersion() {
        allow("s3:GetObject", bucketArn + "/other", "{}");
        assertRefused("s3:GetObject", () -> access.read(role, REGION, name, "input/data", null));

        allow("s3:GetObject", bucketArn + "/input/data", "{}");
        assertArrayEquals(SECOND, access.read(role, REGION, name, "input/data", null).getData());
        assertRefused("s3:GetObjectVersion", () -> access.read(role, REGION, name, "input/data", firstVersion));

        allow("s3:GetObjectVersion", bucketArn + "/input/data", "{}");
        assertArrayEquals(FIRST, access.read(role, REGION, name, "input/data", firstVersion).getData());
    }

    @Test
    void anObjectIsOpenedOnlyByARoleAllowedToReadItAndToUseItsKey() throws IOException {
        KmsKey key = kms.createKey(name, REGION);
        // Stored by the account's root, for whom S3 asks AWS KMS for a data key.
        RequestScopes.callAsCaller(ACCOUNT, REGION, ACCOUNT, null, () -> s3.putObject(name, "input/secret", FIRST,
                "text/plain", Map.of(),
                new PutObjectOptions().withServerSideEncryption("aws:kms").withSseKmsKeyId(key.getArn())));
        allow("s3:GetObject", bucketArn + "/other", "{}");
        assertRefused("s3:GetObject", () -> access.open(role, REGION, name, "input/data"));

        allow("s3:GetObject", bucketArn + "/input/*", "{}");
        try (S3Service.ObjectRead read = access.open(role, REGION, name, "input/data")) {
            assertArrayEquals(SECOND, read.body().readAllBytes());
        }
        assertRefused("kms:Decrypt", () -> access.open(role, REGION, name, "input/secret").close());
    }

    @Test
    void aBucketIsListedOnlyUnderAPrefixTheRoleMayList() {
        allow("s3:ListBucket", bucketArn, "{\"StringEquals\":{\"s3:prefix\":\"input/\"}}");

        assertEquals(List.of("input/data"), access.list(role, REGION, name, "input/").stream()
                .map(S3Object::getKey).toList());
        assertRefused("s3:ListBucket", () -> access.list(role, REGION, name, ""));
    }

    @Test
    void anObjectIsWrittenOnlyByARoleAllowedToWriteIt() {
        allow("s3:GetObject", bucketArn + "/output/*", "{}");
        assertRefused("s3:PutObject", () -> access.write(role, REGION, name, "output/model", FIRST, "text/plain",
                null));
        assertEquals(List.of(), s3.listObjects(name, "output/", null, 10));

        allow("s3:PutObject", bucketArn + "/output/*", "{}");
        access.write(role, REGION, name, "output/model", FIRST, "text/plain", null);
        assertArrayEquals(FIRST, s3.getObject(name, "output/model").getData());
    }

    @Test
    void anObjectWrittenWithAKeyNeedsTheRolesUseOfItAndNamesItToThePolicies() {
        KmsKey key = kms.createKey(name, REGION);
        String encrypted = "{\"StringEquals\":{\"s3:x-amz-server-side-encryption\":\"aws:kms\","
                + "\"s3:x-amz-server-side-encryption-aws-kms-key-id\":\"" + key.getArn() + "\"}}";
        allow("s3:PutObject", bucketArn + "/output/*", encrypted);
        assertRefused("s3:PutObject", () -> access.write(role, REGION, name, "output/model", FIRST, "text/plain",
                null));
        assertRefused("kms:GenerateDataKey", () -> access.write(role, REGION, name, "output/model", FIRST,
                "text/plain", key.getArn()));
        assertEquals(List.of(), s3.listObjects(name, "output/", null, 10));

        iam.putRolePolicy(name, "Key", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"kms:GenerateDataKey",
                 "Resource":"%s"}]}""".formatted(key.getArn()));
        try {
            access.write(role, REGION, name, "output/model", FIRST, "text/plain", key.getKeyId());
        } finally {
            iam.deleteRolePolicy(name, "Key");
        }
        S3Object written = s3.headObject(name, "output/model");
        assertEquals("aws:kms", written.getServerSideEncryption());
        assertEquals(key.getArn(), written.getSseKmsKeyId());
    }

    /** The logs of an EMR cluster among them: what names a key is never stored under other encryption in its place. */
    @Test
    void nothingIsWrittenWithAKeyThatIsMissingOrDisabled() {
        KmsKey disabled = kms.createKey(name, REGION);
        kms.disableKey(disabled.getArn(), REGION);
        allow("*", "*", "{}");
        Map<String, String> refusals = Map.of(disabled.getArn(), "KMS.DisabledException",
                disabled.getArn().replaceFirst("key/.*", "key/00000000-0000-0000-0000-000000000000"),
                "KMS.NotFoundException", "alias/none-" + name, "KMS.NotFoundException");

        refusals.forEach((key, error) -> {
            assertEquals(error, assertThrows(AwsException.class, () -> access.write(role, REGION, name,
                    "output/stdout.gz", FIRST, "text/plain", key)).getErrorCode());
            assertEquals(error, assertThrows(AwsException.class, () -> access.write(role, REGION, name,
                    "output/stdout.gz", new ByteArrayInputStream(FIRST), "text/plain", key)).getErrorCode());
        });
        assertEquals(List.of(), s3.listObjects(name, "output/", null, 10));
    }

    /** S3 reads the key a write names by its ID in the bucket's Region, and so do the policies. */
    @Test
    void aKeyNamedByItsIdIsTheOneOfTheBucketsRegion() {
        String bucket = name + "-eu";
        s3.createBucket(bucket, "eu-west-1");
        KmsKey key = kms.createKey(bucket, "eu-west-1");
        allow("s3:PutObject", "arn:aws:s3:::" + bucket + "/*", "{\"StringEquals\":{"
                + "\"s3:x-amz-server-side-encryption-aws-kms-key-id\":\"" + key.getArn() + "\"}}");
        iam.putRolePolicy(name, "Key", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"kms:GenerateDataKey",
                 "Resource":"%s"}]}""".formatted(key.getArn()));
        try {
            access.write(role, REGION, bucket, "model", FIRST, "text/plain", key.getKeyId());
        } finally {
            iam.deleteRolePolicy(name, "Key");
        }
        assertEquals(key.getArn(), s3.headObject(bucket, "model").getSseKmsKeyId());
    }

    @Test
    void aRoleIsUsedOnlyWhereItTrustsTheServiceForTheResource() {
        allow("s3:*", "*", "{}");
        assertArrayEquals(SECOND, access.read(role, REGION, name, "input/data", null).getData());

        iam.updateAssumeRolePolicy(name, trust(SERVICE, jobArn + "-other"));
        assertNotTrusted();

        iam.updateAssumeRolePolicy(name, trust("lambda.amazonaws.com", jobArn));
        assertNotTrusted();
    }

    @Test
    void nothingIsReadWithoutARole() {
        for (String none : new String[] {null, " "}) {
            AwsException refused = assertThrows(AwsException.class, () -> access.read(
                    new ServiceRole(none, ACCOUNT, SERVICE, jobArn), REGION, name, "input/data", null));
            assertEquals("AccessDenied", refused.getErrorCode());
        }
    }

    @Test
    void aWorkloadsSessionUsesOnlyObjectsItsRoleAndItsSessionPolicyBothAllow() throws IOException {
        allow("s3:*", bucketArn + "/input/*", "{}");
        SessionCreds session = session(allowing("s3:*", bucketArn + "/input/data"));

        assertEquals("input/data", access.head(session, ACCOUNT, REGION, name, "input/data").getKey());
        assertArrayEquals(SECOND, content(session, "input/data"));
        assertWritten(session, "input/data");

        s3.putObject(name, "input/other", FIRST, "text/plain", Map.of());
        assertRefused("s3:GetObject", () -> access.head(session, ACCOUNT, REGION, name, "input/other"));
        assertRefused("s3:GetObject", () -> content(session, "input/other"));
        assertRefused("s3:PutObject", () -> write(session, "input/other"));
        assertArrayEquals(FIRST, s3.getObject(name, "input/other").getData());

        allow("s3:*", bucketArn + "/input/other", "{}");
        assertRefused("s3:GetObject", () -> access.head(session, ACCOUNT, REGION, name, "input/data"));
        assertRefused("s3:GetObject", () -> content(session, "input/data"));
        assertRefused("s3:PutObject", () -> write(session, "input/data"));
    }

    @Test
    void aWorkloadsSessionPolicyDecidesTheUseOfAnObjectsKeyToo() throws IOException {
        String key = kms.createKey(name, REGION).getArn();
        s3.putBucketEncryption(name, """
                <ServerSideEncryptionConfiguration><Rule><ApplyServerSideEncryptionByDefault>
                <SSEAlgorithm>aws:kms</SSEAlgorithm><KMSMasterKeyID>%s</KMSMasterKeyID>
                </ApplyServerSideEncryptionByDefault></Rule></ServerSideEncryptionConfiguration>""".formatted(key));
        allow("*", "*", "{}");
        assertWritten(session(null), "input/encrypted");

        SessionCreds withoutTheKey = session(allowing("s3:*", "*"));
        assertRefused("kms:Decrypt", () -> content(withoutTheKey, "input/encrypted"));
        assertRefused("kms:GenerateDataKey", () -> write(withoutTheKey, "output/encrypted"));
        assertEquals(List.of(), s3.listObjects(name, "output/", null, 10));
    }

    /** A policy's conditions on the encryption of an object are asked of the write that names a key. */
    @Test
    void aWorkloadEncryptsWithTheKeyItsWriteNames() {
        String key = kms.createKey(name, REGION).getArn();
        String condition = """
                {"StringEquals":{"s3:x-amz-server-side-encryption":"aws:kms",
                 "s3:x-amz-server-side-encryption-aws-kms-key-id":"%s"}}""".formatted(key);
        allow("s3:PutObject", "*", condition);
        SessionCreds session = session(null);
        assertRefused("s3:PutObject", () -> write(session, "output/log", null));
        assertRefused("kms:GenerateDataKey", () -> write(session, "output/log", key));
        assertEquals(List.of(), s3.listObjects(name, "output/", null, 10));

        iam.putRolePolicy(name, "Key", allowing("kms:GenerateDataKey", key));
        write(session, "output/log", key.substring(key.lastIndexOf('/') + 1));
        S3Object written = s3.headObject(name, "output/log");
        assertEquals("aws:kms", written.getServerSideEncryption());
        assertEquals(key, written.getSseKmsKeyId());
    }

    /** Completing a multipart upload reads its parts with the key they are encrypted with. */
    @Test
    void anObjectIsWrittenInPartsOnlyByARoleThatMayReadWithItsKeyToo() {
        String key = kms.createKey(name, REGION).getArn();
        PutObjectOptions options = new PutObjectOptions().withServerSideEncryption("aws:kms").withSseKmsKeyId(key)
                .withCallerRole(role.arn());
        iam.putRolePolicy(name, "Write", allowing("kms:GenerateDataKey", key));
        s3.putObject(name, "output/whole", FIRST, "text/plain", Map.of(), options);

        options.withInParts(true);
        assertRefused("kms:Decrypt", () -> s3.putObject(name, "output/log", FIRST, "text/plain", Map.of(), options));
        assertRefused("kms:Decrypt", () -> s3.putObjectFromStream(name, "output/log",
                new ByteArrayInputStream(FIRST), "text/plain", Map.of(), options));

        iam.putRolePolicy(name, "Read", allowing("kms:Decrypt", key));
        s3.putObjectFromStream(name, "output/log", new ByteArrayInputStream(FIRST), "text/plain", Map.of(), options);
        assertEquals(key, s3.headObject(name, "output/log").getSseKmsKeyId());
    }

    @Test
    void aWorkloadWithoutASessionOrPastItsEndUsesNothing() {
        allow("s3:*", "*", "{}");
        SessionCreds ended = session(null);
        credentials.unregister(ACCOUNT, ended.accessKeyId());

        for (SessionCreds none : new SessionCreds[] {null, ended}) {
            assertRefused("no session of a role", () -> access.head(none, ACCOUNT, REGION, name, "input/data"));
            assertRefused("no session of a role", () -> content(none, "input/data"));
            assertRefused("no session of a role", () -> write(none, "output/log"));
        }
    }

    private SessionCreds session(String sessionPolicy) {
        return credentials.forRole(role.arn(), ACCOUNT, "run-" + sessions++, sessionPolicy, List.of()).orElseThrow();
    }

    private byte[] content(SessionCreds session, String key) throws IOException {
        try (S3Service.ObjectRead read = access.open(session, ACCOUNT, REGION, name, key)) {
            return read.body().readAllBytes();
        }
    }

    private void write(SessionCreds session, String key) {
        write(session, key, null);
    }

    private void write(SessionCreds session, String key, String kmsKeyId) {
        access.write(session, ACCOUNT, REGION, name, key, new ByteArrayInputStream(FIRST), "text/plain", kmsKeyId);
    }

    private void assertWritten(SessionCreds session, String key) throws IOException {
        write(session, key);
        assertArrayEquals(FIRST, content(session, key));
    }

    private void assertNotTrusted() {
        for (Executable call : List.<Executable>of(
                () -> access.read(role, REGION, name, "input/data", null),
                () -> access.list(role, REGION, name, "input/"),
                () -> access.write(role, REGION, name, "output/model", FIRST, "text/plain", null))) {
            assertRefused("does not trust " + SERVICE, call);
        }
    }

    private static void assertRefused(String reason, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(reason), refused.getMessage());
    }

    private void allow(String action, String resource, String condition) {
        iam.putRolePolicy(name, "Objects", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"%s",
                 "Condition":%s}]}""".formatted(action, resource, condition));
    }

    private static String allowing(String action, String resource) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"%s"}]}"""
                .formatted(action, resource);
    }

    private static String trust(String service, String source) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
                 "Action":"sts:AssumeRole","Condition":{"ArnEquals":{"aws:SourceArn":"%s"}}}]}"""
                .formatted(service, source);
    }
}
