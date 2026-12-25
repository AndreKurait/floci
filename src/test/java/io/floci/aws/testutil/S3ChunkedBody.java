package io.floci.aws.testutil;

import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.core.common.auth.SigV4aSignature;

import java.io.ByteArrayOutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * An aws-chunked body signed the way an AWS SDK signs one: each chunk over its data and the signature before it,
 * from the request's own signature on, and a trailer last. The parts stay apart so that a test can alter one.
 */
public final class S3ChunkedBody {

    /** One chunk as it is sent; the final one has no data. */
    public record Chunk(byte[] data, String signature) { }

    /** AWS's signers fill a SigV4A signature inside a body up to this length with asterisks. */
    private static final int SIGV4A_LENGTH = 144;
    private static final String EMPTY_SHA256 = Digests.sha256Hex("");

    private final String algorithm;
    private final String accessKeyId;
    private final String secretKey;
    private final String amzDate;
    private final String scope;
    private final List<Chunk> chunks = new ArrayList<>();
    private String previous;
    private String trailerSignature;

    private S3ChunkedBody(String algorithm, String credential, String secretKey, String amzDate, String seed,
                          byte[]... data) throws Exception {
        this.algorithm = algorithm;
        this.accessKeyId = credential.substring(0, credential.indexOf('/'));
        this.scope = credential.substring(credential.indexOf('/') + 1);
        this.secretKey = secretKey;
        this.amzDate = amzDate;
        this.previous = seed;
        for (byte[] chunk : data) {
            chunks.add(new Chunk(chunk, sign("-PAYLOAD", EMPTY_SHA256 + "\n" + Digests.sha256Hex(chunk))));
        }
        chunks.add(new Chunk(new byte[0], sign("-PAYLOAD", EMPTY_SHA256 + "\n" + EMPTY_SHA256)));
    }

    /** The body of a request with the headers {@code signed}, its {@code Authorization} header among them. */
    public static S3ChunkedBody ofHeaders(Map<String, String> signed, String secretKey, byte[]... data)
            throws Exception {
        String authorization = signed.get("Authorization");
        return new S3ChunkedBody(authorization.substring(0, authorization.indexOf(' ')),
                between(authorization, "Credential=", ","), secretKey, signed.get("x-amz-date"),
                authorization.substring(authorization.indexOf("Signature=") + "Signature=".length()), data);
    }

    /** The body of a request sent to a URL presigned with {@code query}. */
    public static S3ChunkedBody ofPresignedQuery(String query, String secretKey, byte[]... data) throws Exception {
        String decoded = URLDecoder.decode(query, StandardCharsets.UTF_8);
        return new S3ChunkedBody(between(decoded, "X-Amz-Algorithm=", "&"), between(decoded, "X-Amz-Credential=", "&"),
                secretKey, between(decoded, "X-Amz-Date=", "&"),
                decoded.substring(decoded.indexOf("X-Amz-Signature=") + "X-Amz-Signature=".length()), data);
    }

    private static String between(String text, String start, String end) {
        int from = text.indexOf(start) + start.length();
        return text.substring(from, text.indexOf(end, from));
    }

    private String sign(String kind, String hashes) throws Exception {
        String stringToSign = algorithm + kind + "\n" + amzDate + "\n" + scope + "\n" + previous + "\n" + hashes;
        if (SigV4aSignature.ALGORITHM.equals(algorithm)) {
            previous = SigV4aSigning.sign(accessKeyId, secretKey, stringToSign);
            return previous + "*".repeat(SIGV4A_LENGTH - previous.length());
        }
        String[] parts = scope.split("/");
        previous = SigV4RequestValidator.hexEncode(SigV4RequestValidator.hmacSha256(
                SigV4RequestValidator.deriveSigningKey(secretKey, parts[0], parts[1], parts[2]), stringToSign));
        return previous;
    }

    /** The chunks, the final one included, for a test to alter. */
    public List<Chunk> chunks() {
        return chunks;
    }

    /** Signs the one trailing header {@code name: value} after the chunks. */
    public S3ChunkedBody signTrailer(String name, String value) throws Exception {
        trailerSignature = sign("-TRAILER", Digests.sha256Hex(name + ":" + value + "\n"));
        return this;
    }

    public String trailerSignature() {
        return trailerSignature;
    }

    /** The body as it is sent, {@code trailerLines} after its final chunk. */
    public byte[] bytes(String... trailerLines) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (Chunk chunk : chunks) {
            String signature = chunk.signature() == null ? "" : ";chunk-signature=" + chunk.signature();
            body.writeBytes((Integer.toHexString(chunk.data().length) + signature + "\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            if (chunk.data().length > 0) {
                body.writeBytes(chunk.data());
                body.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
            }
        }
        for (String line : trailerLines) {
            body.writeBytes((line + "\r\n").getBytes(StandardCharsets.US_ASCII));
        }
        body.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
        return body.toByteArray();
    }
}
