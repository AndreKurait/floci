package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.s3.model.ChecksumAlgorithm;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A state machine's {@code s3:putObject} task stores the members it names as a PutObject with those headers would, or
 * fails as S3 does. A member it dropped would be one a role's policy was asked about and the object was stored without.
 */
class JsonPutObjectTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String BUCKET = "task-bucket";
    private static final String LOCK_BUCKET = "task-lock-bucket";
    /** A bucket that takes ACLs, public ones included, and customer-provided keys, which a new bucket does not. */
    private static final String OPEN_BUCKET = "task-open-bucket";
    private static final String SSE_C_ALLOWED = "<ServerSideEncryptionConfiguration><Rule><BlockedEncryptionTypes>"
            + "<EncryptionType>NONE</EncryptionType></BlockedEncryptionTypes></Rule></ServerSideEncryptionConfiguration>";
    private static final String KEY = "out/result.json";
    private static final byte[] BODY = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);

    /** Every member of the SDK's PutObjectRequest, the three the task reads itself included. */
    private static final Set<String> PUT_OBJECT_MEMBERS = Set.of("ACL", "Body", "Bucket", "CacheControl",
            "ContentDisposition", "ContentEncoding", "ContentLanguage", "ContentLength", "ContentMD5", "ContentType",
            "ChecksumAlgorithm", "ChecksumCRC32", "ChecksumCRC32C", "ChecksumCRC64NVME", "ChecksumSHA1",
            "ChecksumSHA256", "ChecksumSHA512", "ChecksumMD5", "ChecksumXXHASH64", "ChecksumXXHASH3",
            "ChecksumXXHASH128", "Expires", "IfMatch", "IfNoneMatch", "GrantFullControl", "GrantRead", "GrantReadACP",
            "GrantWriteACP", "Key", "WriteOffsetBytes", "Metadata", "ServerSideEncryption", "StorageClass",
            "WebsiteRedirectLocation", "SSECustomerAlgorithm", "SSECustomerKey", "SSECustomerKeyMD5", "SSEKMSKeyId",
            "SSEKMSEncryptionContext", "BucketKeyEnabled", "RequestPayer", "Tagging", "ObjectLockMode",
            "ObjectLockRetainUntilDate", "ObjectLockLegalHoldStatus", "ObjectLockEventHold",
            "ObjectLockEventHoldDurationDays", "ObjectLockEventHoldDurationYears", "ExpectedBucketOwner");

    private static final Set<String> READ_BY_THE_CALLER = Set.of("Bucket", "Key", "Body");

    private S3Service s3Service;
    private String kmsKeyArn;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        InMemoryStorageFactory factory = new InMemoryStorageFactory("000000000000");
        RegionResolver regions = new RegionResolver("us-east-1", "000000000000");
        KmsService kms = new KmsService(factory, regions);
        kmsKeyArn = kms.createKey("task put key", "us-east-1").getArn();
        S3KmsEncryption encryption = new S3KmsEncryption(kms, mock(IamEnforcementFilter.class),
                new RequestContext(), regions, mock(IamService.class), null,
                mock(RoleResourceAccessAuthorizer.class), mock(ServiceWriterKeyAccess.class));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(tempDir.toString());
        when(config.storage().mode()).thenReturn("persistent");
        when(config.storage().services().s3().mode()).thenReturn(Optional.of("persistent"));
        when(config.effectiveBaseUrl()).thenReturn("http://s3.test");
        s3Service = new S3Service(factory, config, null, null, null, null, null,
                regions, JacksonConfig.jsonMapper(), null, encryption);
        s3Service.createBucket(BUCKET, "us-east-1");
        s3Service.createBucket(LOCK_BUCKET, "us-east-1");
        s3Service.setBucketObjectLockEnabled(LOCK_BUCKET);
        s3Service.putBucketVersioning(LOCK_BUCKET, "Enabled");
        s3Service.createBucket(OPEN_BUCKET, "us-east-1", "ObjectWriter", null, null, null, null, null, null);
        s3Service.deletePublicAccessBlock(OPEN_BUCKET);
        s3Service.putBucketEncryption(OPEN_BUCKET, SSE_C_ALLOWED);
    }

    private static ObjectNode members(String... namesAndValues) {
        ObjectNode node = MAPPER.createObjectNode();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            node.put(namesAndValues[i], namesAndValues[i + 1]);
        }
        return node;
    }

    private S3Object put(String bucket, ObjectNode members) {
        return JsonPutObject.put(s3Service, SentRequest.json(members), bucket, KEY, BODY, null);
    }

    private S3Object put(ObjectNode members) {
        return put(BUCKET, members);
    }

    private static String sha256Base64(byte[] data) {
        return ChecksumAlgorithm.SHA256.compute(data);
    }

    private void assertNothingStored(String bucket) {
        AwsException missing = assertThrows(AwsException.class, () -> s3Service.getObject(bucket, KEY));
        assertEquals("NoSuchKey", missing.getErrorCode());
    }

    @Test
    void aTaskWithOnlyABodyStoresAnOctetStream() {
        S3Object stored = put(members());

        assertEquals("application/octet-stream", stored.getContentType());
        assertEquals(BODY.length, s3Service.getObject(BUCKET, KEY).getSize());
        assertTrue(s3Service.getObject(BUCKET, KEY).getTags().isEmpty());
    }

    @Test
    void theContentMembersAreStoredWithTheObject() {
        put(members("ContentType", "application/json", "ContentEncoding", "gzip",
                "ContentDisposition", "attachment; filename=\"result.json\"", "CacheControl", "max-age=60",
                "WebsiteRedirectLocation", "/other.json", "StorageClass", "STANDARD_IA"));

        S3Object stored = s3Service.getObject(BUCKET, KEY);
        assertEquals("application/json", stored.getContentType());
        assertEquals("gzip", stored.getContentEncoding());
        assertEquals("attachment; filename=\"result.json\"", stored.getContentDisposition());
        assertEquals("max-age=60", stored.getCacheControl());
        assertEquals("/other.json", stored.getWebsiteRedirectLocation());
        assertEquals("STANDARD_IA", stored.getStorageClass());
    }

    @Test
    void theAwsChunkedMarkerIsNotStoredAsAContentEncoding() {
        put(members("ContentEncoding", "aws-chunked,gzip"));

        assertEquals("gzip", s3Service.getObject(BUCKET, KEY).getContentEncoding());
    }

    @Test
    void userMetadataIsStoredWithLowerCasedNames() {
        ObjectNode request = members();
        request.putObject("Metadata").put("Team", "data").put("run-id", "42").put(" ", "blank");

        put(request);

        assertEquals(Map.of("team", "data", "run-id", "42"), s3Service.getObject(BUCKET, KEY).getMetadata());
    }

    @Test
    void metadataThatIsNotAMapOfStringsIsRefused() {
        ObjectNode request = members();
        request.putObject("Metadata").putObject("nested").put("a", "b");

        AwsException refused = assertThrows(AwsException.class, () -> put(request));

        assertEquals("InvalidArgument", refused.getErrorCode());
        assertNothingStored(BUCKET);
    }

    @Test
    void theTaggingMemberTagsTheObject() {
        put(members("Tagging", "team=data&env=dev"));

        assertEquals(Map.of("team", "data", "env", "dev"), s3Service.getObject(BUCKET, KEY).getTags());
    }

    @Test
    void aTaggingMemberThatIsNotValidTagsIsRefusedLikeTheHeader() {
        AwsException refused = assertThrows(AwsException.class,
                () -> put(members("Tagging", "a=1&a=2")));

        assertEquals("InvalidArgument", refused.getErrorCode());
        assertNothingStored(BUCKET);
    }

    @Test
    void theEncryptionMembersAreStoredWithTheObject() {
        String context = Base64.getEncoder().encodeToString("{\"purpose\":\"test\"}".getBytes(StandardCharsets.UTF_8));

        put(members("ServerSideEncryption", "aws:kms", "SSEKMSKeyId", kmsKeyArn,
                "BucketKeyEnabled", "true", "SSEKMSEncryptionContext", context));

        S3Object stored = s3Service.getObject(BUCKET, KEY);
        assertEquals("aws:kms", stored.getServerSideEncryption());
        assertEquals(kmsKeyArn, stored.getSseKmsKeyId());
        assertTrue(stored.isBucketKeyEnabled());
        assertEquals(Map.of("purpose", "test"), stored.getSseKmsEncryptionContext());
    }

    @Test
    void aKmsKeyIdWithoutKmsEncryptionIsRefusedLikeTheHeader() {
        AwsException refused = assertThrows(AwsException.class,
                () -> put(members("SSEKMSKeyId", "1234abcd-12ab-34cd-56ef-1234567890ab")));

        assertEquals("InvalidArgument", refused.getErrorCode());
        assertNothingStored(BUCKET);
    }

    @Test
    void theCustomerKeyMembersAreStoredAsTheirDigest() throws NoSuchAlgorithmException {
        byte[] rawKey = new byte[32];
        Arrays.fill(rawKey, (byte) 7);
        String key = Base64.getEncoder().encodeToString(rawKey);
        String keyMd5 = Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(rawKey));

        put(OPEN_BUCKET, members("SSECustomerAlgorithm", "AES256", "SSECustomerKey", key, "SSECustomerKeyMD5", keyMd5));

        S3Object stored = s3Service.getObject(OPEN_BUCKET, KEY);
        assertEquals("AES256", stored.getSseCustomerAlgorithm());
        assertEquals(keyMd5, stored.getSseCustomerKeyMd5());
    }

    @Test
    void aCustomerKeyOnABucketThatBlocksCustomerKeysIsRefusedLikeTheHeaders() throws NoSuchAlgorithmException {
        byte[] rawKey = new byte[32];
        Arrays.fill(rawKey, (byte) 7);
        String key = Base64.getEncoder().encodeToString(rawKey);
        String keyMd5 = Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(rawKey));

        AwsException refused = assertThrows(AwsException.class, () -> put(
                members("SSECustomerAlgorithm", "AES256", "SSECustomerKey", key, "SSECustomerKeyMD5", keyMd5)));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertNothingStored(BUCKET);
    }

    @Test
    void aCustomerKeyMemberWithoutTheOthersIsRefusedLikeTheHeaders() {
        AwsException refused = assertThrows(AwsException.class,
                () -> put(members("SSECustomerAlgorithm", "AES256")));

        assertEquals("InvalidRequest", refused.getErrorCode());
        assertNothingStored(BUCKET);
    }

    @Test
    void theAclAndGrantMembersAreStoredAsTheObjectsAcl() {
        put(OPEN_BUCKET, members("ACL", "public-read"));
        assertTrue(s3Service.getObject(OPEN_BUCKET, KEY).getAcl().contains("AllUsers"));

        put(OPEN_BUCKET, members("GrantRead", "uri=\"http://acs.amazonaws.com/groups/global/AllUsers\""));
        String granted = s3Service.getObject(OPEN_BUCKET, KEY).getAcl();
        assertNotNull(granted);
        assertTrue(granted.contains("AllUsers"));
        assertTrue(granted.contains("READ"));
    }

    @Test
    void anAclMemberOnABucketThatEnforcesOwnershipIsRefusedLikeTheHeader() {
        AwsException refused = assertThrows(AwsException.class, () -> put(members("ACL", "public-read")));

        assertEquals("AccessControlListNotSupported", refused.getErrorCode());
        assertNothingStored(BUCKET);
    }

    @Test
    void theObjectLockMembersAreStoredWithTheObject() {
        Instant until = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);

        put(LOCK_BUCKET, members("ObjectLockMode", "GOVERNANCE", "ObjectLockRetainUntilDate", until.toString(),
                "ObjectLockLegalHoldStatus", "ON"));

        S3Object stored = s3Service.getObject(LOCK_BUCKET, KEY);
        assertEquals("GOVERNANCE", stored.getObjectLockMode());
        assertEquals(until, stored.getRetainUntilDate());
        assertEquals("ON", stored.getLegalHoldStatus());
    }

    @Test
    void anObjectLockMemberOnABucketWithoutObjectLockIsRefusedAndNothingIsStored() {
        AwsException refused = assertThrows(AwsException.class,
                () -> put(members("ObjectLockLegalHoldStatus", "ON")));

        assertEquals("InvalidRequest", refused.getErrorCode());
        assertNothingStored(BUCKET);
    }

    @Test
    void aRetentionModeWithoutADateIsRefusedLikeTheHeaders() {
        AwsException refused = assertThrows(AwsException.class,
                () -> put(LOCK_BUCKET, members("ObjectLockMode", "GOVERNANCE")));

        assertEquals("InvalidArgument", refused.getErrorCode());
        assertNothingStored(LOCK_BUCKET);
    }

    @Test
    void aRetentionDateWithoutAModeIsRefusedLikeTheHeaders() {
        AwsException refused = assertThrows(AwsException.class,
                () -> put(LOCK_BUCKET, members("ObjectLockRetainUntilDate", "2099-01-01T00:00:00Z")));

        assertEquals("InvalidArgument", refused.getErrorCode());
        assertNothingStored(LOCK_BUCKET);
    }

    @Test
    void aRetentionModeThatIsNeitherGovernanceNorComplianceIsRefused() {
        AwsException refused = assertThrows(AwsException.class,
                () -> put(LOCK_BUCKET, members("ObjectLockMode", "SOMETIMES",
                        "ObjectLockRetainUntilDate", "2099-01-01T00:00:00Z")));

        assertEquals("InvalidArgument", refused.getErrorCode());
        assertNothingStored(LOCK_BUCKET);
    }

    @Test
    void aRetentionDateThatIsNoTimestampIsRefused() {
        AwsException refused = assertThrows(AwsException.class,
                () -> put(LOCK_BUCKET, members("ObjectLockMode", "GOVERNANCE",
                        "ObjectLockRetainUntilDate", "tomorrow")));

        assertEquals("InvalidArgument", refused.getErrorCode());
        assertNothingStored(LOCK_BUCKET);
    }

    @Test
    void aRetentionDateThatHasPassedIsRefused() {
        AwsException refused = assertThrows(AwsException.class,
                () -> put(LOCK_BUCKET, members("ObjectLockMode", "GOVERNANCE",
                        "ObjectLockRetainUntilDate", "2020-01-01T00:00:00Z")));

        assertEquals("The retain until date must be in the future!", refused.getMessage());
        assertNothingStored(LOCK_BUCKET);
    }

    @Test
    void ifNoneMatchStarFailsWhereTheKeyAlreadyHoldsAnObject() {
        put(members());

        AwsException refused = assertThrows(AwsException.class,
                () -> put(members("IfNoneMatch", "*", "ContentType", "text/plain")));

        assertEquals("PreconditionFailed", refused.getErrorCode());
        assertEquals(412, refused.getHttpStatus());
        assertEquals("application/octet-stream", s3Service.getObject(BUCKET, KEY).getContentType());
    }

    @Test
    void ifNoneMatchStarStoresWhereTheKeyIsFree() {
        put(members("IfNoneMatch", "*"));

        assertEquals(BODY.length, s3Service.getObject(BUCKET, KEY).getSize());
    }

    @Test
    void ifMatchWithTheCurrentETagReplacesTheObject() {
        S3Object first = put(members());

        put(members("IfMatch", first.getETag(), "ContentType", "text/plain"));

        assertEquals("text/plain", s3Service.getObject(BUCKET, KEY).getContentType());
    }

    @Test
    void ifMatchWithAnotherETagFailsAndLeavesTheObjectAlone() {
        put(members());

        AwsException refused = assertThrows(AwsException.class,
                () -> put(members("IfMatch", "\"0123456789abcdef0123456789abcdef\"", "ContentType", "text/plain")));

        assertEquals("PreconditionFailed", refused.getErrorCode());
        assertEquals("application/octet-stream", s3Service.getObject(BUCKET, KEY).getContentType());
    }

    @Test
    void ifMatchWhereTheKeyHoldsNothingFails() {
        AwsException refused = assertThrows(AwsException.class,
                () -> put(members("IfMatch", "\"0123456789abcdef0123456789abcdef\"")));

        assertEquals("NoSuchKey", refused.getErrorCode());
        assertNothingStored(BUCKET);
    }

    @Test
    void aWildcardIfMatchAndAnIfNoneMatchOfATagAreNotImplementedAsOnTheEndpoint() {
        AwsException ifMatch = assertThrows(AwsException.class, () -> put(members("IfMatch", "*")));
        AwsException ifNoneMatch = assertThrows(AwsException.class,
                () -> put(members("IfNoneMatch", "\"0123456789abcdef0123456789abcdef\"")));

        assertEquals("NotImplemented", ifMatch.getErrorCode());
        assertEquals(501, ifMatch.getHttpStatus());
        assertEquals("NotImplemented", ifNoneMatch.getErrorCode());
        assertNothingStored(BUCKET);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ObjectLockEventHold", "ObjectLockEventHoldDurationDays",
            "ObjectLockEventHoldDurationYears", "WriteOffsetBytes"})
    void aMemberSetsAHeaderS3DoesNotImplementFailsTheTaskAndStoresNothing(String member) {
        AwsException refused = assertThrows(AwsException.class, () -> put(LOCK_BUCKET, members(member, "1")));

        assertEquals("NotImplemented", refused.getErrorCode());
        assertEquals(501, refused.getHttpStatus());
        assertNothingStored(LOCK_BUCKET);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ChecksumMD5", "ChecksumSHA512", "ChecksumXXHASH128", "ChecksumXXHASH3",
            "ChecksumXXHASH64"})
    void anIntegrityMemberOfAnAlgorithmFlociDoesNotComputeFailsTheTaskAndStoresNothing(String member) {
        AwsException refused = assertThrows(AwsException.class, () -> put(members(member, "AAAA")));

        assertEquals("InvalidRequest", refused.getErrorCode());
        assertNothingStored(BUCKET);
    }

    @Test
    void anIntegrityMemberNamingAnAlgorithmFlociDoesComputeIsNotListedAsUnsupported() {
        for (String member : JsonPutObject.UNSUPPORTED_CHECKSUMS) {
            String algorithm = member.substring("Checksum".length());
            assertFalse(Arrays.stream(ChecksumAlgorithm.values()).anyMatch(each -> each.name().equals(algorithm)),
                    member + " is an algorithm Floci computes, so the task must store it");
        }
    }

    @Test
    void aChecksumTheBodyMatchesIsStoredAsSent() {
        String sha256 = sha256Base64(BODY);

        put(members("ChecksumAlgorithm", "SHA256", "ChecksumSHA256", sha256));

        assertEquals(sha256, s3Service.getObject(BUCKET, KEY).getChecksum().getChecksumSHA256());
    }

    @Test
    void aChecksumTheBodyDoesNotMatchFailsAndStoresNothing() {
        String other = sha256Base64("another body".getBytes(StandardCharsets.UTF_8));

        AwsException refused = assertThrows(AwsException.class,
                () -> put(members("ChecksumSHA256", other)));

        assertEquals("BadDigest", refused.getErrorCode());
        assertNothingStored(BUCKET);
    }

    @Test
    void aContentMd5TheBodyDoesNotMatchFailsAndStoresNothing() throws NoSuchAlgorithmException {
        String other = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("MD5").digest("another body".getBytes(StandardCharsets.UTF_8)));

        AwsException refused = assertThrows(AwsException.class, () -> put(members("ContentMD5", other)));

        assertEquals("BadDigest", refused.getErrorCode());
        assertNothingStored(BUCKET);
    }

    @Test
    void aChecksumAlgorithmFlociDoesNotComputeFailsTheTask() {
        AwsException refused = assertThrows(AwsException.class,
                () -> put(members("ChecksumAlgorithm", "SHA512")));

        assertEquals("InvalidRequest", refused.getErrorCode());
        assertNothingStored(BUCKET);
    }

    @Test
    void theMembersADirectPutObjectDoesNotActOnEitherDoNotStopTheTask() {
        S3Object stored = put(members("ContentLanguage", "en", "ContentLength", "11", "Expires",
                "2099-01-01T00:00:00Z", "RequestPayer", "requester"));

        assertEquals(BODY.length, stored.getSize());
    }

    @Test
    void anExpectedBucketOwnerThatOwnsTheBucketStoresTheObject() {
        S3Object stored = put(members("ExpectedBucketOwner", "000000000000"));

        assertEquals(BODY.length, stored.getSize());
        assertEquals(BODY.length, s3Service.getObject(BUCKET, KEY).getSize());
    }

    @ParameterizedTest
    @ValueSource(strings = {"111122223333", ""})
    void anExpectedBucketOwnerThatDoesNotOwnTheBucketIsRefusedAndNothingIsStored(String owner) {
        AwsException refused = assertThrows(AwsException.class,
                () -> put(members("ExpectedBucketOwner", owner)));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertNothingStored(BUCKET);
    }

    @Test
    void aMemberThatIsAListOrAnObjectIsRefusedInsteadOfStoredAsAnEmptyValue() {
        ObjectNode request = members();
        request.putArray("ContentType").add("text/plain");

        AwsException refused = assertThrows(AwsException.class, () -> put(request));

        assertEquals("InvalidArgument", refused.getErrorCode());
        assertNothingStored(BUCKET);
    }

    @Test
    void aMemberSetToNullIsAsIfItWasNotNamed() {
        ObjectNode request = members();
        request.putNull("WriteOffsetBytes");
        request.putNull("ServerSideEncryption");

        S3Object stored = put(request);

        S3Object unnamed = put(members());
        assertEquals(unnamed.getServerSideEncryption(), stored.getServerSideEncryption());
        assertNotEquals("aws:kms", stored.getServerSideEncryption());
    }

    @Test
    void everyPutObjectMemberIsAppliedRefusedOrIgnoredAndNoneTwice() {
        Set<String> classified = new HashSet<>(READ_BY_THE_CALLER);
        int count = READ_BY_THE_CALLER.size();
        for (Set<String> group : Set.of(JsonPutObject.APPLIED, JsonPutObject.UNIMPLEMENTED,
                JsonPutObject.UNSUPPORTED_CHECKSUMS, JsonPutObject.IGNORED)) {
            classified.addAll(group);
            count += group.size();
        }

        assertEquals(PUT_OBJECT_MEMBERS, classified);
        assertEquals(PUT_OBJECT_MEMBERS.size(), count, "a member is in two groups");
    }

    @Test
    void everyMemberTheTaskAppliesChangesWhatIsStoredOrFailsTheTask() {
        // The value that each applied member is set to in this test; with it the member's own effect shows.
        Map<String, String> examples = Map.ofEntries(
                Map.entry("ACL", "public-read"),
                Map.entry("CacheControl", "no-cache"),
                Map.entry("ContentDisposition", "inline"),
                Map.entry("ContentEncoding", "gzip"),
                Map.entry("ContentType", "text/plain"),
                Map.entry("GrantFullControl", "uri=\"http://acs.amazonaws.com/groups/global/AllUsers\""),
                Map.entry("GrantRead", "uri=\"http://acs.amazonaws.com/groups/global/AllUsers\""),
                Map.entry("GrantReadACP", "uri=\"http://acs.amazonaws.com/groups/global/AllUsers\""),
                Map.entry("GrantWriteACP", "uri=\"http://acs.amazonaws.com/groups/global/AllUsers\""),
                Map.entry("StorageClass", "STANDARD_IA"),
                Map.entry("Tagging", "a=b"),
                Map.entry("WebsiteRedirectLocation", "/elsewhere"));

        for (Map.Entry<String, String> example : examples.entrySet()) {
            assertTrue(JsonPutObject.APPLIED.contains(example.getKey()), example.getKey());
            S3Object plain = put(OPEN_BUCKET, members());
            S3Object set = put(OPEN_BUCKET, members(example.getKey(), example.getValue()));
            assertNotEquals(describe(plain), describe(set), example.getKey() + " changed nothing about the stored object");
        }
    }

    private static String describe(S3Object object) {
        return String.join("|", String.valueOf(object.getAcl()), String.valueOf(object.isBucketKeyEnabled()),
                String.valueOf(object.getCacheControl()), String.valueOf(object.getContentDisposition()),
                String.valueOf(object.getContentEncoding()), String.valueOf(object.getContentType()),
                String.valueOf(object.getStorageClass()), String.valueOf(object.getTags()),
                String.valueOf(object.getWebsiteRedirectLocation()));
    }
}
