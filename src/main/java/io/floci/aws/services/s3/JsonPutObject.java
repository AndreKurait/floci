package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.UrlEncodedTags;
import io.floci.aws.services.s3.model.ChecksumAlgorithm;
import io.floci.aws.services.s3.model.ChecksumType;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.S3Checksum;
import io.floci.aws.services.s3.model.S3Object;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * A PutObject that a service makes as a role from the SDK's JSON members (a state machine's {@code s3:putObject} task),
 * stored as the S3 endpoint stores the same request made with headers. Each member is read as the policy checks read it
 * ({@link SentRequest#value}), so the request a role's policy was asked about is the one that is stored, and is then
 * one of three things:
 *
 * <ul>
 * <li>{@link #APPLIED}: set through {@link PutObjectOptions}, or the content type, user metadata and integrity values
 * the endpoint takes from the same request, and refused as the endpoint refuses a bad value of it;</li>
 * <li>{@link #UNIMPLEMENTED} and {@link #UNSUPPORTED_CHECKSUMS}: not something Floci can store, so the request fails
 * as S3 fails a request that sends it ({@code NotImplemented} for a header S3 does not implement,
 * {@code InvalidRequest} for a checksum algorithm Floci does not compute), and nothing is stored;</li>
 * <li>{@link #IGNORED}: a member a direct PutObject does not act on either, so the task treats it the same.</li>
 * </ul>
 *
 * A name that is no PutObject member is not read, as the policy checks do not read it.
 */
public final class JsonPutObject {

    private static final String DEFAULT_CONTENT_TYPE = "application/octet-stream";

    /** The members the task stores, apart from {@code Bucket}, {@code Key} and {@code Body} the caller reads. */
    static final Set<String> APPLIED = Set.of("ACL", "BucketKeyEnabled", "CacheControl", "ChecksumAlgorithm",
            "ChecksumCRC32", "ChecksumCRC32C", "ChecksumCRC64NVME", "ChecksumSHA1", "ChecksumSHA256",
            "ContentDisposition", "ContentEncoding", "ContentMD5", "ContentType", "ExpectedBucketOwner",
            "GrantFullControl", "GrantRead", "GrantReadACP", "GrantWriteACP", "IfMatch", "IfNoneMatch", "Metadata",
            "ObjectLockLegalHoldStatus",
            "ObjectLockMode", "ObjectLockRetainUntilDate", "SSECustomerAlgorithm", "SSECustomerKey",
            "SSECustomerKeyMD5", "SSEKMSEncryptionContext", "SSEKMSKeyId", "ServerSideEncryption", "StorageClass",
            "Tagging", "WebsiteRedirectLocation");

    /** The members that fail the task: headers S3 does not implement for these requests. */
    static final Set<String> UNIMPLEMENTED = Set.of("ObjectLockEventHold", "ObjectLockEventHoldDurationDays",
            "ObjectLockEventHoldDurationYears", "WriteOffsetBytes");

    /** The integrity members for algorithms AWS takes and Floci does not compute. */
    static final Set<String> UNSUPPORTED_CHECKSUMS = Set.of("ChecksumMD5", "ChecksumSHA512", "ChecksumXXHASH128",
            "ChecksumXXHASH3", "ChecksumXXHASH64");

    /** The members a direct PutObject reads and does nothing with. */
    static final Set<String> IGNORED = Set.of("ContentLanguage", "ContentLength", "Expires", "RequestPayer");

    private JsonPutObject() {
    }

    /**
     * Stores {@code data} at {@code bucket}/{@code key} as the members of {@code request} ask, or fails as S3 fails
     * the same request. Nothing is stored when any member is refused.
     *
     * @param callerRole the ARN of the role the put is made as, whose policies the KMS request of an SSE-KMS put is
     *                   checked against; null for a put made as the request's own caller
     * @throws AwsException a member is one S3 refuses, or one Floci cannot store
     */
    public static S3Object put(S3Service s3Service, SentRequest request, String bucket, String key, byte[] data,
                               String callerRole) {
        rejectUnstorable(request);
        String ifMatch = text(request, "IfMatch");
        String ifNoneMatch = text(request, "IfNoneMatch");
        rejectUnimplementedPutConditions(ifMatch, ifNoneMatch);
        Map<String, String> tags = UrlEncodedTags.parse(text(request, "Tagging"));
        String mode = text(request, "ObjectLockMode");
        String retainUntil = text(request, "ObjectLockRetainUntilDate");
        String legalHold = text(request, "ObjectLockLegalHoldStatus");
        checkObjectLockMembers(mode, retainUntil, legalHold);
        String websiteRedirectLocation = S3Service.validatedWebsiteRedirectLocation(
                text(request, "WebsiteRedirectLocation"));
        PutObjectOptions options = new PutObjectOptions()
                .withStorageClass(text(request, "StorageClass"))
                .withContentEncoding(persistedContentEncoding(text(request, "ContentEncoding")))
                .withObjectLockMode(mode)
                .withRetainUntilDate(retainUntil == null ? null : retainUntilDate(retainUntil))
                .withLegalHoldStatus(legalHold)
                .withContentDisposition(text(request, "ContentDisposition"))
                .withCacheControl(text(request, "CacheControl"))
                .withWebsiteRedirectLocation(websiteRedirectLocation)
                .withServerSideEncryption(text(request, "ServerSideEncryption"))
                .withSseKmsKeyId(text(request, "SSEKMSKeyId"))
                .withBucketKeyEnabled(bucketKeyChoice(text(request, "BucketKeyEnabled")))
                .withSseKmsEncryptionContext(S3Service.providedEncryptionContext(
                        text(request, "SSEKMSEncryptionContext")))
                .withSseCustomerAlgorithm(text(request, "SSECustomerAlgorithm"))
                .withSseCustomerKey(text(request, "SSECustomerKey"))
                .withSseCustomerKeyMd5(text(request, "SSECustomerKeyMD5"))
                .withAcl(text(request, "ACL"))
                .withGrantRead(text(request, "GrantRead"))
                .withGrantFullControl(text(request, "GrantFullControl"))
                .withGrantReadAcp(text(request, "GrantReadACP"))
                .withGrantWriteAcp(text(request, "GrantWriteACP"))
                .withChecksumAlgorithm(text(request, "ChecksumAlgorithm"))
                .withClientChecksum(clientChecksum(request))
                .withIfMatch(ifMatch)
                .withIfNoneMatch(ifNoneMatch)
                .withExpectedBucketOwner(text(request, "ExpectedBucketOwner"))
                .withTagging(tags)
                .withCallerRole(callerRole);
        String contentType = text(request, "ContentType");
        return s3Service.putObject(bucket, key, new ByteArrayInputStream(data), uploadChecksums(request),
                contentType == null ? DEFAULT_CONTENT_TYPE : contentType, userMetadata(request), options,
                data.length);
    }

    /** The members of {@link #UNIMPLEMENTED} and {@link #UNSUPPORTED_CHECKSUMS} a request names, refused. */
    private static void rejectUnstorable(SentRequest request) {
        for (String member : UNIMPLEMENTED) {
            if (request.value(member) != null) {
                throw notImplemented();
            }
        }
        for (String member : UNSUPPORTED_CHECKSUMS) {
            if (request.value(member) != null) {
                ChecksumAlgorithm.fromWireValue(member.substring("Checksum".length()));
            }
        }
    }

    /**
     * The text of {@code member} as a header would carry it, null where the request does not send it. A member that is
     * a list or an object is no text, so it is refused rather than stored as the empty value the policy checks read it
     * as.
     */
    private static String text(SentRequest request, String member) {
        JsonNode node = request.body() == null ? null : request.body().path(member);
        if (node != null && node.isContainer()) {
            throw new AwsException("InvalidArgument", member + " must be a string.", 400,
                    Map.of("ArgumentName", member));
        }
        return request.value(member);
    }

    // Members are judged one by one, so a "*" inside an If-Match list cannot stand in for the ETag
    // it is listed beside.
    private static void rejectUnimplementedPutConditions(String ifMatch, String ifNoneMatch) {
        if ((ifMatch != null && anyEntityTag(ifMatch, "*"::equals))
                || (ifNoneMatch != null && anyEntityTag(ifNoneMatch, tag -> !"*".equals(tag)))) {
            throw notImplemented();
        }
    }

    private static boolean anyEntityTag(String headerValue, Predicate<String> test) {
        // A limit of -1 keeps empty members, so a header of only commas is still judged.
        for (String candidate : headerValue.split(",", -1)) {
            if (test.test(S3Service.normalizeEntityTag(candidate))) {
                return true;
            }
        }
        return false;
    }

    private static AwsException notImplemented() {
        return new AwsException("NotImplemented",
                "A header you provided implies functionality that is not implemented.", 501);
    }

    /** A mode and a retain-until date come together, the mode is GOVERNANCE or COMPLIANCE, a legal hold ON or OFF. */
    private static void checkObjectLockMembers(String mode, String retainUntil, String legalHold) {
        if ((mode == null) != (retainUntil == null)) {
            throw new AwsException("InvalidArgument",
                    "x-amz-object-lock-retain-until-date and x-amz-object-lock-mode must both be supplied", 400,
                    Map.of("ArgumentName",
                            mode == null ? "x-amz-object-lock-mode" : "x-amz-object-lock-retain-until-date"));
        }
        if (mode != null && !"GOVERNANCE".equals(mode) && !"COMPLIANCE".equals(mode)) {
            throw new AwsException("InvalidArgument", "Unknown wormMode directive.", 400,
                    Map.of("ArgumentName", "x-amz-object-lock-mode", "ArgumentValue", mode));
        }
        S3ObjectLockSettings.requireLegalHoldHeader(legalHold);
    }

    private static Instant retainUntilDate(String retainUntil) {
        try {
            return Instant.parse(retainUntil);
        } catch (DateTimeParseException e) {
            throw new AwsException("InvalidArgument",
                    "The x-amz-object-lock-retain-until-date header must be an ISO 8601 timestamp.", 400,
                    Map.of("ArgumentName", "x-amz-object-lock-retain-until-date", "ArgumentValue", retainUntil));
        }
    }

    /** Strips the {@code aws-chunked} transfer marker, as the endpoint does before it persists the value. */
    private static String persistedContentEncoding(String contentEncoding) {
        if (contentEncoding == null) {
            return null;
        }
        StringBuilder result = new StringBuilder();
        for (String token : contentEncoding.split(",")) {
            String trimmed = token.trim();
            if (!trimmed.equalsIgnoreCase("aws-chunked")) {
                if (!result.isEmpty()) {
                    result.append(",");
                }
                result.append(trimmed);
            }
        }
        return result.isEmpty() ? null : result.toString();
    }

    private static Boolean bucketKeyChoice(String value) {
        return value == null ? null : Boolean.valueOf(value.trim());
    }

    /** The checksum values the request sends, which the object is stored with as sent. */
    private static S3Checksum clientChecksum(SentRequest request) {
        String crc32 = text(request, "ChecksumCRC32");
        String crc32c = text(request, "ChecksumCRC32C");
        String crc64nvme = text(request, "ChecksumCRC64NVME");
        String sha1 = text(request, "ChecksumSHA1");
        String sha256 = text(request, "ChecksumSHA256");
        if (crc32 == null && crc32c == null && crc64nvme == null && sha1 == null && sha256 == null) {
            return null;
        }
        S3Checksum checksum = new S3Checksum();
        checksum.setChecksumCRC32(crc32);
        checksum.setChecksumCRC32C(crc32c);
        checksum.setChecksumCRC64NVME(crc64nvme);
        checksum.setChecksumSHA1(sha1);
        checksum.setChecksumSHA256(sha256);
        checksum.setChecksumType(ChecksumType.FULL_OBJECT);
        return checksum;
    }

    /** The integrity values the body is checked against: {@code ContentMD5} and each checksum value sent. */
    private static UploadChecksums uploadChecksums(SentRequest request) {
        Map<ChecksumAlgorithm, String> claimed = new EnumMap<>(ChecksumAlgorithm.class);
        for (ChecksumAlgorithm algorithm : ChecksumAlgorithm.values()) {
            String value = text(request, "Checksum" + algorithm.name());
            if (value != null) {
                claimed.put(algorithm, value);
            }
        }
        return new UploadChecksums(text(request, "ContentMD5"), claimed);
    }

    /** The {@code Metadata} map as the endpoint reads {@code x-amz-meta-} headers: lower-cased names, none blank. */
    private static Map<String, String> userMetadata(SentRequest request) {
        Map<String, String> metadata = new LinkedHashMap<>();
        JsonNode node = request.body() == null ? null : request.body().path("Metadata");
        if (node == null || node.isMissingNode() || node.isNull()) {
            return metadata;
        }
        if (!node.isObject()) {
            throw metadataNotStrings();
        }
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            if (entry.getValue().isContainer()) {
                throw metadataNotStrings();
            }
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            String value = JsonNodes.asText(entry.getValue(), null);
            if (!name.isBlank() && value != null) {
                metadata.putIfAbsent(name, value);
            }
        }
        return metadata;
    }

    private static AwsException metadataNotStrings() {
        return new AwsException("InvalidArgument", "Metadata must be a map of strings.", 400,
                Map.of("ArgumentName", "Metadata"));
    }
}
