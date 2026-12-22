package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsCanonicalUserId;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * One request in a bucket's server access log, in the space-delimited format of the S3 User Guide's "Amazon S3 server
 * access log format". A field Floci can't tell, or that doesn't apply, is {@code -}, as the guide lets any field be:
 * the turn-around time, the TLS cipher suite, the access point and whether an ACL was required, and the source Region,
 * which S3 leaves {@code -} for a request from outside AWS.
 *
 * @param bucketOwner the source bucket's owner
 * @param requester   the caller's ARN, the owner for the account's own root credentials, or null when unsigned
 * @param key         the key, URL-encoded as a request path carries it, or null when the request names none
 * @param requestLine the request's method, URI as sent and HTTP version
 * @param bytesSent   the bytes of the response body, or null for none
 * @param objectSize  the size of the object the request concerns, or null when it concerns none
 * @param totalMillis the milliseconds from receiving the request to answering it, or null when unknown
 */
record S3AccessLogRecord(String bucketOwner, String bucket, Instant time, String remoteIp, String requester,
                         String requestId, String operation, String key, String requestLine, int status,
                         String errorCode, Long bytesSent, Long objectSize, Long totalMillis, String referer,
                         String userAgent, String versionId, String hostId, String signatureVersion,
                         String authenticationType, String hostHeader, String tlsVersion) {

    static final int MAX_RECORD_BYTES = 16_384;
    private static final DateTimeFormatter LEGACY_TIME =
            DateTimeFormatter.ofPattern("dd/MMM/yyyy:HH:mm:ss Z", Locale.ENGLISH).withZone(ZoneOffset.UTC);

    S3AccessLogRecord(Instant received, String remoteIp, String requester, String operation,
                      String key, String requestLine, String referer, String userAgent,
                      String versionId, String host, boolean headerVerified,
                      int status, String errorCode, String requestId, String hostId,
                      long bytesSent, Long objectSize) {
        this(null, null, received, remoteIp, requester, requestId, operation, key, requestLine, status,
                errorCode, bytesSent, objectSize, null, referer, userAgent, versionId, hostId,
                headerVerified ? "SigV4" : null, headerVerified ? "AuthHeader" : null, host, null);
    }

    Instant received() {
        return time;
    }

    String host() {
        return hostHeader;
    }

    boolean headerVerified() {
        return "SigV4".equals(signatureVersion) && "AuthHeader".equals(authenticationType);
    }

    S3AccessLogRecord completed(int finalStatus, String finalRequestId, String finalHostId,
                               Long finalBytesSent, Long finalObjectSize, long elapsedMillis) {
        return new S3AccessLogRecord(bucketOwner, bucket, time, remoteIp, requester, finalRequestId, operation, key,
                requestLine, finalStatus, finalStatus >= 300 ? errorCode : null,
                finalBytesSent, finalObjectSize, elapsedMillis, referer, userAgent, versionId,
                finalHostId, signatureVersion, authenticationType, hostHeader, tlsVersion);
    }

    byte[] bytes(String account, String bucket) {
        boolean authenticated = headerVerified();
        String line = String.join(" ",
                AwsCanonicalUserId.forAccount(account), legacyField(bucket),
                "[" + LEGACY_TIME.format(time) + "]", legacyField(remoteIp),
                legacyField(authenticated ? requester : null), legacyField(requestId), legacyField(operation), legacyField(key),
                legacyQuoted(requestLine), Integer.toString(status), legacyField(errorCode),
                bytesSent != null && bytesSent > 0 ? Long.toString(bytesSent) : "-",
                objectSize == null ? "-" : Long.toString(objectSize),
                "-", "-", legacyQuoted(referer), legacyQuoted(userAgent), legacyField(versionId), legacyField(hostId),
                authenticated ? "SigV4" : "-", "-", authenticated ? "AuthHeader" : "-",
                legacyField(hostHeader), "-", "-", "-", "-");
        // AWS quotes these fields without a backslash escape convention. HTTP rejects CR/LF;
        // refuse any remaining raw control rather than inventing a different public format.
        if (line.chars().anyMatch(character -> character < 32 || character == 127)) {
            return null;
        }
        for (String token : List.of(legacyField(bucket), legacyField(remoteIp), legacyField(requester), legacyField(operation),
                legacyField(key), legacyField(versionId), legacyField(hostHeader), legacyField(errorCode), legacyField(requestId), legacyField(hostId))) {
            if (token.chars().anyMatch(Character::isWhitespace)) {
                return null;
            }
        }
        byte[] result = (line + "\n").getBytes(StandardCharsets.UTF_8);
        return result.length <= MAX_RECORD_BYTES ? result : null;
    }

    private static String legacyField(String value) {
        return value == null || value.isEmpty() ? "-" : value;
    }

    private static String legacyQuoted(String value) {
        return "\"" + legacyField(value) + "\"";
    }

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("'['dd/MMM/yyyy:HH:mm:ss Z']'", Locale.ENGLISH).withZone(ZoneOffset.UTC);

    /** This record in another bucket's log, under another operation and key, as a copy's read is recorded. */
    S3AccessLogRecord inBucket(String bucketOwner, String bucket, String operation, String key, String versionId) {
        return new S3AccessLogRecord(bucketOwner, bucket, time, remoteIp, requester, requestId, operation, key,
                requestLine, status, errorCode, bytesSent, objectSize, totalMillis, referer, userAgent, versionId,
                hostId, signatureVersion, authenticationType, hostHeader, tlsVersion);
    }

    /** This record for one object of a batch, as {@code DeleteObjects} records each object it deletes. */
    S3AccessLogRecord forObject(String operation, String key, String versionId) {
        return new S3AccessLogRecord(bucketOwner, bucket, time, remoteIp, requester, requestId, operation, key,
                requestLine, status, null, null, null, totalMillis, referer, userAgent, versionId, hostId,
                signatureVersion, authenticationType, hostHeader, tlsVersion);
    }

    /** The record as a line of the log, without its newline. */
    String line() {
        return String.join(" ",
                field(bucketOwner),
                field(bucket),
                TIME.format(time),
                field(remoteIp),
                field(requester),
                field(requestId),
                field(operation),
                field(key),
                quoted(requestLine),
                String.valueOf(status),
                field(errorCode),
                bytesSent == null || bytesSent == 0 ? "-" : String.valueOf(bytesSent),
                objectSize == null ? "-" : String.valueOf(objectSize),
                totalMillis == null ? "-" : String.valueOf(totalMillis),
                "-",
                quoted(referer),
                quoted(userAgent),
                field(versionId),
                field(hostId),
                field(signatureVersion),
                "-",
                field(authenticationType),
                field(hostHeader),
                field(tlsVersion),
                "-",
                "-",
                "-");
    }

    // A value that would split the line, as a space would, is not one the format can carry.
    private static String field(String value) {
        return value == null || value.isEmpty() || value.chars().anyMatch(Character::isWhitespace) ? "-" : value;
    }

    // As the guide shows a header's value, which it notes may carry unescaped quotes from the user's input.
    private static String quoted(String value) {
        return "\"" + (value == null || value.isEmpty() ? "-" : value.replace('\n', ' ').replace('\r', ' ')) + "\"";
    }
}
