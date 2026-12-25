package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.ResteasyRequests;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.core.common.auth.SigV4aSignature;
import jakarta.ws.rs.container.ContainerRequestContext;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.SortedMap;
import java.util.function.BiPredicate;

/**
 * The signatures inside a signed aws-chunked upload, each checked over its chunk and the signature before it. The
 * first chunk follows the signature of the request itself, and the trailing headers, where
 * {@code x-amz-content-sha256} announces signed ones, follow the final chunk (Amazon S3 User Guide, "Transferring
 * Payload in Multiple Chunks" and "Signature calculations for trailing headers").
 */
final class ChunkSignatures {

    private static final String PROPERTY = ChunkSignatures.class.getName();
    private static final String HMAC_ALGORITHM = "AWS4-HMAC-SHA256";
    private static final String TRAILER = "-TRAILER";
    private static final String EMPTY_SHA256 = Digests.sha256Hex("");
    /** AWS's signers fill a SigV4A chunk signature up to one length with these, which the next one does not cover. */
    private static final String PADDING = "\\*+$";

    private final String algorithm;
    private final String dateAndScope;
    private final BiPredicate<String, String> verifier;
    private final boolean signedTrailer;
    private String previous;

    private ChunkSignatures(String algorithm, String dateAndScope, BiPredicate<String, String> verifier,
                            boolean signedTrailer, String seed) {
        this.algorithm = algorithm;
        this.dateAndScope = dateAndScope;
        this.verifier = verifier;
        this.signedTrailer = signedTrailer;
        this.previous = seed;
    }

    /**
     * What the chunks of a request have to be signed as, or null when its payload has no signed chunks.
     *
     * @param payloadHash the payload hash the request's own signature covers
     * @param seed the request's own signature, which has been verified
     * @param region the Region of the credential scope, or null for SigV4A, whose scope names none
     */
    static ChunkSignatures following(String payloadHash, String seed, String accessKeyId, String secretKey,
                                     String amzDate, String region) {
        if (!S3Controller.declaresStreamingPayload(payloadHash) || !payloadHash.startsWith("STREAMING-AWS4-")) {
            return null;
        }
        String date = amzDate.substring(0, 8);
        String scope = date + (region == null ? "" : "/" + region) + "/s3/aws4_request";
        return new ChunkSignatures(region == null ? SigV4aSignature.ALGORITHM : HMAC_ALGORITHM, amzDate + "\n" + scope,
                region == null ? SigV4aSignature.verifier(secretKey, accessKeyId) : hmac(secretKey, date, region),
                payloadHash.endsWith(TRAILER), seed);
    }

    private static BiPredicate<String, String> hmac(String secretKey, String date, String region) {
        try {
            byte[] key = SigV4RequestValidator.deriveSigningKey(secretKey, date, region, "s3");
            return (stringToSign, signature) -> MessageDigest.isEqual(
                    hmacHex(key, stringToSign).getBytes(StandardCharsets.UTF_8),
                    signature.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to derive the signing key", e);
        }
    }

    private static String hmacHex(byte[] key, String stringToSign) {
        try {
            return SigV4RequestValidator.hexEncode(SigV4RequestValidator.hmacSha256(key, stringToSign));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to sign a chunk", e);
        }
    }

    /** Has the body of {@code request} checked against {@code signatures} as it is decoded; null checks nothing. */
    static void expect(ContainerRequestContext request, ChunkSignatures signatures) {
        if (signatures != null) {
            request.setProperty(PROPERTY, signatures);
        }
    }

    /** What the body of the current request has to be signed as; null when no signature of it was verified. */
    static ChunkSignatures ofCurrentRequest() {
        ContainerRequestContext request = ResteasyRequests.current();
        return request != null && request.getProperty(PROPERTY) instanceof ChunkSignatures signatures
                ? signatures : null;
    }

    /** Whether the trailing headers are signed too. */
    boolean signedTrailer() {
        return signedTrailer;
    }

    /** Checks the signature of the next chunk, whose data has the hex digest {@code sha256}. */
    void verifyChunk(String sha256, String signature) {
        verify("-PAYLOAD", EMPTY_SHA256 + "\n" + sha256, signature);
    }

    /** Checks the signature of the final chunk, which has no data. */
    void verifyFinalChunk(String signature) {
        verifyChunk(EMPTY_SHA256, signature);
    }

    /** Checks the signature of the trailing headers, whose names are in lower case. */
    void verifyTrailer(SortedMap<String, String> headers, String signature) {
        StringBuilder canonical = new StringBuilder();
        headers.forEach((name, value) -> canonical.append(name).append(':').append(value).append('\n'));
        verify(TRAILER, Digests.sha256Hex(canonical.toString()), signature);
    }

    private void verify(String kind, String hashes, String signature) {
        String unpadded = signature == null ? null : signature.replaceFirst(PADDING, "");
        if (unpadded == null || !verifier.test(
                algorithm + kind + "\n" + dateAndScope + "\n" + previous + "\n" + hashes, unpadded)) {
            throw mismatch();
        }
        previous = unpadded;
    }

    static AwsException mismatch() {
        return new AwsException("SignatureDoesNotMatch", "The request signature we calculated does not "
                + "match the signature you provided. Check your key and signing method.", 403);
    }
}
