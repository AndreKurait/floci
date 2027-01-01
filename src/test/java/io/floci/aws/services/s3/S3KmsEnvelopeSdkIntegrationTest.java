package io.floci.aws.services.s3;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.S3TestClients;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.CreateGrantResponse;
import software.amazon.awssdk.services.kms.model.GenerateDataKeyResponse;
import software.amazon.awssdk.services.kms.model.GrantConstraints;
import software.amazon.awssdk.services.kms.model.KmsException;
import software.amazon.awssdk.services.kms.model.ReEncryptRequest;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ChecksumAlgorithm;
import software.amazon.awssdk.services.s3.model.ChecksumType;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.floci.aws.testing.IamTestPolicies.both;
import static io.floci.aws.testing.IamTestPolicies.deny;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class S3KmsEnvelopeSdkIntegrationTest {

    @RegisterExtension
    final TestAccount account = new TestAccount();
    private final S3Client s3 = account.client(S3Client.builder().forcePathStyle(true));
    private final KmsClient kms = account.client(KmsClient.builder());
    private final String bucket = "kms-envelope-" + UUID.randomUUID();
    private String keyArn;
    private AccessKey user;
    private String principal;
    private S3Client caller;
    private KmsClient direct;

    @BeforeEach
    void setup() {
        s3.createBucket(request -> request.bucket(bucket));
        keyArn = kms.createKey().keyMetadata().arn();
        user = account.user(allow("\"s3:*\"", "*"));
        principal = "arn:aws:iam::" + account.id() + ":user/" + user.userName();
        caller = account.client(S3Client.builder().forcePathStyle(true), user);
        direct = account.client(KmsClient.builder(), user);
    }

    @Test
    void putRequiresAnExistingKmsKey() {
        assertThrows(S3Exception.class, () ->
                put(s3, "missing", UUID.randomUUID().toString(), "must not be stored"));
        assertEquals(0, objects());
    }

    @Test
    void putRequiresGenerateDataKeyPermission() {
        denied(() -> put(caller, "denied", keyArn, "must not be stored"));
        assertEquals(0, objects());
    }

    @Test
    void getRequiresDecryptPermission() {
        put(s3, "private", keyArn, "KMS envelope protected body");
        denied(() -> read(caller, "private"));
    }

    @Test
    void disablingTheWrappingKeyPreventsReadingTheObject() {
        put(s3, "disabled", keyArn, "KMS envelope protected body");
        kms.disableKey(request -> request.keyId(keyArn));
        assertThrows(S3Exception.class, () -> read(s3, "disabled"));
    }

    @Test
    void multipartInitiationRequiresGenerateDataKeyPermission() {
        denied(() -> caller.createMultipartUpload(request -> request.bucket(bucket).key("multipart")
                .serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(keyArn)));
        assertEquals(0, s3.listMultipartUploads(request -> request.bucket(bucket)).uploads().size());
    }

    @Test
    void authorizedCallerRoundTripsAndCopiesEncryptedRanges() {
        account.setPolicy(user, allow("[\"s3:*\",\"kms:GenerateDataKey\",\"kms:Decrypt\"]", "*"));
        byte[] body = new byte[150_000];
        new Random(24).nextBytes(body);
        caller.putObject(request -> request.bucket(bucket).key("roundtrip")
                        .serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(keyArn),
                RequestBody.fromBytes(body));
        assertArrayEquals(body,
                caller.getObjectAsBytes(request -> request.bucket(bucket).key("roundtrip")).asByteArray());
        assertArrayEquals(Arrays.copyOfRange(body, 65_530, 65_560),
                caller.getObjectAsBytes(request -> request.bucket(bucket).key("roundtrip")
                        .range("bytes=65530-65559")).asByteArray());
        caller.copyObject(request -> request.copySource(bucket + "/roundtrip").destinationBucket(bucket)
                .destinationKey("copy").serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(keyArn));
        assertArrayEquals(body, caller.getObjectAsBytes(request -> request.bucket(bucket).key("copy")).asByteArray());
    }

    @Test
    void multipartReplacementCompletesAndAbortRemovesUpload() {
        String upload = s3.createMultipartUpload(request -> request.bucket(bucket).key("parts")
                .serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(keyArn)).uploadId();
        s3.uploadPart(request -> request.bucket(bucket).key("parts").uploadId(upload).partNumber(1),
                RequestBody.fromString("old part"));
        String tag = s3.uploadPart(request -> request.bucket(bucket).key("parts").uploadId(upload).partNumber(1),
                RequestBody.fromString("replacement")).eTag();
        s3.completeMultipartUpload(request -> request.bucket(bucket).key("parts").uploadId(upload)
                .multipartUpload(parts -> parts.parts(part -> part.partNumber(1).eTag(tag))));
        assertEquals("replacement", s3.getObjectAsBytes(request -> request.bucket(bucket).key("parts")).asUtf8String());
        String abort = s3.createMultipartUpload(request -> request.bucket(bucket).key("abort")
                .serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(keyArn)).uploadId();
        s3.uploadPart(request -> request.bucket(bucket).key("abort").uploadId(abort).partNumber(1),
                RequestBody.fromString("discarded"));
        s3.abortMultipartUpload(request -> request.bucket(bucket).key("abort").uploadId(abort));
        assertEquals(0, s3.listMultipartUploads(request -> request.bucket(bucket)).uploads().size());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 65536, 65537})
    void multipartCompositeChecksumRoundTripsAcrossFrameBoundaries(int tailSize) {
        byte[] first = new byte[5 * 1024 * 1024];
        byte[] last = new byte[tailSize];
        new Random(37).nextBytes(first);
        new Random(41).nextBytes(last);
        String upload = s3.createMultipartUpload(request -> request.bucket(bucket).key("framed-parts")
                .serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(keyArn)
                .checksumAlgorithm(ChecksumAlgorithm.SHA256).checksumType(ChecksumType.COMPOSITE)).uploadId();
        UploadPartResponse partOne = s3.uploadPart(request -> request.bucket(bucket).key("framed-parts")
                .uploadId(upload).partNumber(1).checksumAlgorithm(ChecksumAlgorithm.SHA256),
                RequestBody.fromBytes(first));
        UploadPartResponse partTwo = s3.uploadPart(request -> request.bucket(bucket).key("framed-parts")
                .uploadId(upload).partNumber(2).checksumAlgorithm(ChecksumAlgorithm.SHA256),
                RequestBody.fromBytes(last));
        s3.completeMultipartUpload(request -> request.bucket(bucket).key("framed-parts").uploadId(upload)
                .checksumType(ChecksumType.COMPOSITE).multipartUpload(parts -> parts.parts(
                        CompletedPart.builder().partNumber(1).eTag(partOne.eTag())
                                .checksumSHA256(partOne.checksumSHA256()).build(),
                        CompletedPart.builder().partNumber(2).eTag(partTwo.eTag())
                                .checksumSHA256(partTwo.checksumSHA256()).build())));
        byte[] expected = Arrays.copyOf(first, first.length + last.length);
        System.arraycopy(last, 0, expected, first.length, last.length);
        assertArrayEquals(expected, s3.getObjectAsBytes(request -> request.bucket(bucket)
                .key("framed-parts")).asByteArray());
        assertArrayEquals(last, s3.getObjectAsBytes(request -> request.bucket(bucket)
                .key("framed-parts").range("bytes=" + first.length + "-")).asByteArray());
    }

    @Test
    void keyPolicyServiceAndEncryptionContextConditionsAreEnforced() {
        setKeyPolicy("""
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Principal":{"AWS":"%s"},
                  "Action":["kms:GenerateDataKey","kms:Decrypt"],"Resource":"*",
                  "Condition":{"StringEquals":{
                    "kms:ViaService":"s3.us-east-1.amazonaws.com",
                    "kms:EncryptionContext:aws:s3:arn":"arn:aws:s3:::%s/allowed"
                  }}
                }]}
                """.formatted(principal, bucket));
        put(caller, "allowed", keyArn, "conditional body");
        assertEquals("conditional body", read(caller, "allowed"));
        denied(() -> put(caller, "wrong-context", keyArn, "refused"));
        makesNoDataKey(Map.of("aws:s3:arn", "arn:aws:s3:::" + bucket + "/allowed"));
    }

    @Test
    void explicitKeyPolicyDenyOverridesCallerIdentityGrant() {
        account.setPolicy(user, allow("[\"s3:*\",\"kms:*\"]", "*"));
        setKeyPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Deny","Principal":"*","Action":"kms:GenerateDataKey","Resource":"*"}
                ]}
                """);
        denied(() -> put(caller, "denied-policy", keyArn, "refused"));
        assertEquals(0, objects());
    }

    @Test
    void awsManagedS3KeyAllowsOnlyDelegatedSameAccountUse() {
        put(caller, "managed", null, "managed body");
        assertEquals("managed body", read(caller, "managed"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nativeGrantContextKeysIgnoreCaseAndValuesRemainCaseSensitive(boolean equals) {
        closeKey(keyArn);
        Map<String, String> tenant = Map.of("Tenant", "allowed");
        grant(kms, equals ? equalTo(tenant) : holding(tenant), "GenerateDataKey");
        makesADataKey(Map.of("tenant", "allowed"));
        makesNoDataKey(Map.of("tenant", "Allowed"));
        makesNoDataKey(Map.of("other", "allowed"));
        makesADataKey(Map.of("Tenant", "allowed"));
        Map<String, String> distinctKeys = Map.of("tenant", "allowed", "purpose", "different");
        if (equals) {
            makesNoDataKey(distinctKeys);
        } else {
            makesADataKey(distinctKeys);
        }
    }

    @Test
    void nativeGrantEnforcesEncryptionContextAndRevocation() {
        closeKey(keyArn);
        String grant = grant(kms, equalTo(Map.of("aws:s3:arn", "arn:aws:s3:::" + bucket + "/granted")),
                "GenerateDataKey", "Decrypt").grantId();
        put(caller, "granted", keyArn, "grant body");
        assertEquals("grant body", read(caller, "granted"));
        denied(() -> put(caller, "not-granted", keyArn, "refused"));
        kms.revokeGrant(request -> request.keyId(keyArn).grantId(grant));
        denied(() -> read(caller, "granted"));
    }

    @Test
    void identityPolicyCannotManufactureItsOwnKeyGrant() {
        account.setPolicy(user, allow("[\"s3:*\",\"kms:*\"]", "*"));
        setKeyPolicy(EMPTY_POLICY_DOCUMENT);
        keyDenied(() -> grant(direct, null, "GenerateDataKey", "Decrypt"));
        keyDenied(() -> direct.putKeyPolicy(request -> request.keyId(keyArn).policyName("default").policy("""
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Principal":"*","Action":"kms:*","Resource":"*"
                }]}
                """).bypassPolicyLockoutSafetyCheck(true)));
    }

    /** A browser's form reaches the buckets of its caller's account, so this bucket is there, its key in another. */
    @Test
    void numericForeignCallerRetainsItsAccountForDelegatedKms() {
        String foreignAccount = "222222222222";
        S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), foreignAccount, Region.US_EAST_1);
        KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1);
        s3.createBucket(request -> request.bucket(bucket));
        String keyArn = kms.createKey().keyMetadata().arn();
        String credential = foreignAccount + "/" + LocalDate.now(ZoneOffset.UTC)
                .format(DateTimeFormatter.BASIC_ISO_DATE) + "/us-east-1/s3/aws4_request";
        s3.putBucketPolicy(request -> request.bucket(bucket).policy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},
                   "Action":["s3:PutObject","s3:GetObject"],"Resource":"arn:aws:s3:::%s/*"}]}
                """.formatted(foreignAccount, bucket)));
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},
                   "Action":"kms:*","Resource":"*"},
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},
                   "Action":["kms:GenerateDataKey","kms:Decrypt"],"Resource":"*",
                   "Condition":{"StringEquals":{"kms:CallerAccount":"%s"}}}]}
                """;
        kms.putKeyPolicy(request -> request.keyId(keyArn).policyName("default")
                .policy(policy.formatted("000000000000", foreignAccount, foreignAccount)));
        s3.putBucketEncryption(request -> request.bucket(bucket).serverSideEncryptionConfiguration(configuration ->
                configuration.rules(rule -> rule.applyServerSideEncryptionByDefault(defaults ->
                        defaults.sseAlgorithm(ServerSideEncryption.AWS_KMS).kmsMasterKeyID(keyArn)))));
        given().multiPart("key", "numeric")
                .multiPart("x-amz-credential", credential)
                .multiPart("file", "upload.txt", "numeric caller".getBytes(StandardCharsets.UTF_8), "text/plain")
                .when().post(AwsTestClients.endpoint().resolve("/" + bucket)).then().statusCode(204);
        assertEquals("numeric caller", read(s3, "numeric"));
        kms.putKeyPolicy(request -> request.keyId(keyArn).policyName("default")
                .policy(policy.formatted("000000000000", foreignAccount, "333333333333")));
        given().multiPart("key", "denied-numeric")
                .multiPart("x-amz-credential", credential)
                .multiPart("file", "upload.txt", "denied".getBytes(StandardCharsets.UTF_8), "text/plain")
                .when().post(AwsTestClients.endpoint().resolve("/" + bucket)).then().statusCode(403);
        assertEquals(1, s3.listObjectsV2(request -> request.bucket(bucket)).keyCount());
        S3TestClients.deleteBucket(s3, bucket);
        kms.scheduleKeyDeletion(request -> request.keyId(keyArn).pendingWindowInDays(7));
    }

    @Test
    void nativeDescribeKeyHonorsCallerAccountWithoutEncryptionContext() {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"%s"},
                   "Action":"kms:DescribeKey","Resource":"*",
                   "Condition":{"StringEquals":{"kms:CallerAccount":"%s"}}},
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},
                   "Action":["kms:PutKeyPolicy","kms:ScheduleKeyDeletion"],"Resource":"*"}]}
                """;
        account.setPolicy(user, allow("\"kms:DescribeKey\"", "*"));
        kms.putKeyPolicy(request -> request.keyId(keyArn).policyName("default")
                .policy(policy.formatted(principal, account.id(), account.id())));
        assertEquals(keyArn, direct.describeKey(request -> request.keyId(keyArn)).keyMetadata().arn());
        kms.putKeyPolicy(request -> request.keyId(keyArn).policyName("default")
                .policy(policy.formatted(principal, "999999999999", account.id())));
        keyDenied(() -> direct.describeKey(request -> request.keyId(keyArn)));
    }

    @Test
    void multipartCustomerKeyDoesNotRequireBucketDefaultKmsPermission() {
        s3.putBucketEncryption(request -> request.bucket(bucket).serverSideEncryptionConfiguration(configuration ->
                configuration.rules(rule -> rule.applyServerSideEncryptionByDefault(defaults ->
                        defaults.sseAlgorithm(ServerSideEncryption.AWS_KMS).kmsMasterKeyID(keyArn))
                        .blockedEncryptionTypes(blocked -> blocked.encryptionTypeWithStrings("NONE")))));
        String customerKey = Base64.getEncoder().encodeToString(new byte[32]);
        String customerMd5 = "cLyPS3KoaSFGi/joRB3OUQ==";
        String upload = caller.createMultipartUpload(request -> request.bucket(bucket).key("customer-parts")
                .sseCustomerAlgorithm("AES256").sseCustomerKey(customerKey).sseCustomerKeyMD5(customerMd5)).uploadId();
        byte[] data = "customer multipart bytes".getBytes(StandardCharsets.UTF_8);
        String tag = caller.uploadPart(request -> request.bucket(bucket).key("customer-parts").uploadId(upload)
                .partNumber(1).sseCustomerAlgorithm("AES256").sseCustomerKey(customerKey)
                .sseCustomerKeyMD5(customerMd5), RequestBody.fromBytes(data)).eTag();
        caller.completeMultipartUpload(request -> request.bucket(bucket).key("customer-parts").uploadId(upload)
                .sseCustomerAlgorithm("AES256").sseCustomerKey(customerKey).sseCustomerKeyMD5(customerMd5)
                .multipartUpload(parts -> parts.parts(part -> part.partNumber(1).eTag(tag))));
        assertArrayEquals(data, caller.getObjectAsBytes(request -> request.bucket(bucket).key("customer-parts")
                .sseCustomerAlgorithm("AES256").sseCustomerKey(customerKey).sseCustomerKeyMD5(customerMd5))
                .asByteArray());
        assertNull(caller.headObject(request -> request.bucket(bucket).key("customer-parts")
                .sseCustomerAlgorithm("AES256").sseCustomerKey(customerKey).sseCustomerKeyMD5(customerMd5))
                .ssekmsKeyId());
        assertThrows(S3Exception.class, () -> caller.getObjectAsBytes(request ->
                request.bucket(bucket).key("customer-parts")));
    }

    @Test
    void nativeGrantConstraintValuesRemainLiteral() {
        closeKey(keyArn);
        grant(kms, equalTo(Map.of("purpose", "${aws:PrincipalAccount}")), "GenerateDataKey");
        makesNoDataKey(Map.of("purpose", account.id()));
        makesADataKey(Map.of("purpose", "${aws:PrincipalAccount}"));
        makesNoDataKey(Map.of("purpose", "${aws:principalaccount}"));
    }

    @Test
    void nativeGrantManagementOperationsIgnoreEncryptionContextConstraints() {
        closeKey(keyArn);
        String grant = grant(kms, equalTo(Map.of("purpose", "allowed")),
                "DescribeKey", "RetireGrant", "GenerateDataKey").grantId();
        assertEquals(keyArn, direct.describeKey(request -> request.keyId(keyArn)).keyMetadata().arn());
        makesNoDataKey(null);
        makesNoDataKey(Map.of("purpose", "denied"));
        makesADataKey(Map.of("purpose", "allowed"));
        direct.retireGrant(request -> request.keyId(keyArn).grantId(grant));
        keyDenied(() -> direct.describeKey(request -> request.keyId(keyArn)));
    }

    @Test
    void nativeRetirementPermissionCannotDeleteAnotherGrantOnTheSameKey() {
        closeKey(keyArn);
        String permitted = grant(kms, null, "RetireGrant").grantId();
        String other = grant(kms, null, "DescribeKey").grantId();
        String token = grant(kms, null, "Encrypt").grantToken();
        keyDenied(() -> direct.retireGrant(request -> request.keyId(keyArn).grantId(other)));
        keyDenied(() -> direct.retireGrant(request -> request.grantToken(token)));
        assertEquals(3, grants());
        direct.retireGrant(request -> request.keyId(keyArn).grantId(permitted));
        assertEquals(2, grants());
    }

    @Test
    void nativeRetiringPrincipalCanRetireOnlyItsGrantWithoutOperationPermission() {
        closeKey(keyArn);
        String root = "arn:aws:iam::" + account.id() + ":root";
        String permitted = kms.createGrant(request -> request.keyId(keyArn).granteePrincipal(root)
                .retiringPrincipal(principal).operationsWithStrings("DescribeKey")).grantId();
        String token = kms.createGrant(request -> request.keyId(keyArn).granteePrincipal(root)
                .retiringPrincipal(principal).operationsWithStrings("Encrypt")).grantToken();
        String other = kms.createGrant(request -> request.keyId(keyArn).granteePrincipal(root)
                .operationsWithStrings("DescribeKey")).grantId();
        keyDenied(() -> direct.retireGrant(request -> request.keyId(keyArn).grantId(other)));
        direct.retireGrant(request -> request.keyId(keyArn).grantId(permitted));
        direct.retireGrant(request -> request.grantToken(token));
        assertEquals(1, grants());
    }

    @Test
    void childGrantCannotEscalateOperationsOrCombineParents() {
        grant(kms, null, "CreateGrant", "Encrypt");
        grant(kms, null, "Decrypt");
        assertEquals(400, assertThrows(KmsException.class, () -> grant(direct, null, "Decrypt")).statusCode());
        assertEquals(2, grants());
        grant(direct, null, "Encrypt");
    }

    @Test
    void childGrantMustRetainOrStrengthenParentConstraints() {
        grant(kms, holding(Map.of("Department", "IT")), "CreateGrant", "Decrypt");
        for (Map<String, String> pairs : List.of(Map.<String, String>of(), Map.of("Department", "HR"),
                Map.of("department", "IT"))) {
            assertThrows(KmsException.class, () -> grant(direct, holding(pairs), "Decrypt"));
        }
        assertEquals(1, grants());
        grant(direct, equalTo(Map.of("Department", "IT", "Purpose", "Test")), "Decrypt");
    }

    @Test
    void combinedParentGrantCannotDelegateSubsetOnlyAuthority() {
        Map<String, String> tenant = Map.of("Tenant", "A");
        GrantConstraints constraints = equalTo(tenant).toBuilder().encryptionContextSubset(tenant).build();
        grant(kms, constraints, "CreateGrant", "GenerateDataKey");
        keyDenied(() -> grant(direct, holding(tenant), "GenerateDataKey"));
        assertEquals(1, grants());
        grant(direct, constraints, "GenerateDataKey");
        makesADataKey(tenant);
        makesNoDataKey(Map.of("Tenant", "A", "Purpose", "B"));
    }

    @Test
    void childGrantCannotReplaceTheParentValueThroughACaseFoldedKey() {
        GrantConstraints parent = holding(Map.of("Tenant", "A"));
        grant(kms, parent, "CreateGrant", "GenerateDataKey");
        keyDenied(() -> grant(direct, parent.toBuilder().encryptionContextEquals(Map.of("tenant", "B")).build(),
                "GenerateDataKey"));
        assertEquals(1, grants());
    }

    @Test
    void equivalentCaseFoldedChildGrantWorksAfterParentRevocation() {
        GrantConstraints parent = holding(Map.of("Tenant", "A"));
        String grant = grant(kms, parent, "CreateGrant", "GenerateDataKey").grantId();
        grant(direct, parent.toBuilder().encryptionContextEquals(Map.of("tenant", "A")).build(), "GenerateDataKey");
        kms.revokeGrant(request -> request.keyId(keyArn).grantId(grant));
        makesADataKey(Map.of("tenant", "A"));
        makesNoDataKey(Map.of("tenant", "B"));
    }

    @Test
    void independentPolicyCreateGrantIsNotLimitedByParentGrant() {
        grant(kms, null, "CreateGrant");
        account.setPolicy(user, allow("\"kms:CreateGrant\"", "*"));
        grant(direct, null, "Decrypt");
    }

    @Test
    void nativeReEncryptUsesDirectionalGrantsAndContexts() {
        verifyReEncryptGrants(kms.createKey().keyMetadata().arn(), Map.of(), Map.of());
    }

    @Test
    void nativeReEncryptUsesSeparateContextsOnTheSameKey() {
        verifyReEncryptGrants(keyArn, Map.of("purpose", "source"), Map.of("purpose", "destination"));
    }

    private void verifyReEncryptGrants(String destination, Map<String, String> sourceContext,
                                       Map<String, String> destinationContext) {
        String allowed = allow("\"kms:*\"", "*");
        account.setPolicy(user, allowed);
        SdkBytes ciphertext = kms.encrypt(request -> request.keyId(keyArn)
                .plaintext(SdkBytes.fromUtf8String("directional grant body"))
                .encryptionContext(sourceContext)).ciphertextBlob();
        for (String key : Set.copyOf(List.of(keyArn, destination))) {
            closeKey(key);
        }
        ReEncryptRequest reEncrypt = ReEncryptRequest.builder().ciphertextBlob(ciphertext)
                .destinationKeyId(destination).sourceEncryptionContext(sourceContext)
                .destinationEncryptionContext(destinationContext).build();
        String sourceGrant = grant(kms, keyArn, sourceContext.isEmpty() ? null : equalTo(sourceContext),
                "ReEncryptFrom").grantId();
        keyDenied(() -> direct.reEncrypt(reEncrypt));
        String destinationGrant = grant(kms, destination,
                destinationContext.isEmpty() ? null : equalTo(destinationContext), "ReEncryptTo").grantId();
        SdkBytes result = direct.reEncrypt(reEncrypt).ciphertextBlob();
        assertEquals("directional grant body", kms.decrypt(request -> request.ciphertextBlob(result)
                .encryptionContext(destinationContext)).plaintext().asUtf8String());
        account.setPolicy(user, both(allowed, deny(allow("\"kms:ReEncryptTo\"", destination))));
        keyDenied(() -> direct.reEncrypt(reEncrypt));
        account.setPolicy(user, allowed);
        kms.revokeGrant(request -> request.keyId(keyArn).grantId(sourceGrant));
        keyDenied(() -> direct.reEncrypt(reEncrypt.toBuilder().sourceKeyId(keyArn).build()));
        kms.revokeGrant(request -> request.keyId(destination).grantId(destinationGrant));
    }

    private void put(S3Client by, String object, String key, String body) {
        by.putObject(request -> request.bucket(bucket).key(object)
                .serverSideEncryption(ServerSideEncryption.AWS_KMS).ssekmsKeyId(key), RequestBody.fromString(body));
    }

    private String read(S3Client by, String object) {
        return by.getObjectAsBytes(request -> request.bucket(bucket).key(object)).asUtf8String();
    }

    private int objects() {
        return s3.listObjectsV2(request -> request.bucket(bucket)).keyCount();
    }

    private void setKeyPolicy(String policy) {
        setKeyPolicy(keyArn, policy);
    }

    /** Leaves {@code key} to the account's root user alone, so that anyone else uses it by a grant. */
    private void closeKey(String key) {
        String root = "arn:aws:iam::" + account.id() + ":root";
        setKeyPolicy(key, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"kms:*","Resource":"*",
                   "Condition":{"StringEquals":{"aws:PrincipalArn":"%s"}}}]}
                """.formatted(root, root));
    }

    private void setKeyPolicy(String key, String policy) {
        kms.putKeyPolicy(request -> request.keyId(key).policyName("default").policy(policy)
                .bypassPolicyLockoutSafetyCheck(true));
    }

    private CreateGrantResponse grant(KmsClient by, GrantConstraints constraints, String... operations) {
        return grant(by, keyArn, constraints, operations);
    }

    private CreateGrantResponse grant(KmsClient by, String key, GrantConstraints constraints, String... operations) {
        return by.createGrant(request -> request.keyId(key).granteePrincipal(principal)
                .operationsWithStrings(operations).constraints(constraints));
    }

    private int grants() {
        return kms.listGrants(request -> request.keyId(keyArn)).grants().size();
    }

    private static GrantConstraints equalTo(Map<String, String> context) {
        return GrantConstraints.builder().encryptionContextEquals(context).build();
    }

    private static GrantConstraints holding(Map<String, String> context) {
        return GrantConstraints.builder().encryptionContextSubset(context).build();
    }

    private void makesADataKey(Map<String, String> context) {
        assertEquals(32, dataKey(context).plaintext().asByteArray().length);
    }

    private void makesNoDataKey(Map<String, String> context) {
        keyDenied(() -> dataKey(context));
    }

    private GenerateDataKeyResponse dataKey(Map<String, String> context) {
        return direct.generateDataKey(request -> request.keyId(keyArn).keySpec("AES_256").encryptionContext(context));
    }

    private static void denied(Executable call) {
        assertAwsError("AccessDenied", 403, call);
    }

    private static void keyDenied(Executable call) {
        assertAwsError("AccessDeniedException", 400, call);
    }
}
