package io.floci.aws.services.s3;

import io.floci.aws.testing.ValidateSignaturesProfile;
import io.floci.aws.testutil.S3ChunkedBody;
import io.floci.aws.testutil.S3ChunkedBody.Chunk;
import io.floci.aws.testutil.S3RequestSigner;
import io.floci.aws.testutil.S3SigV4aRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * Where S3 verifies a request's signature, it verifies the signatures inside a signed aws-chunked body too, and stores
 * nothing of a body whose chunks are not the signed ones.
 */
@QuarkusTest
@TestProfile(ValidateSignaturesProfile.class)
class S3ChunkSignatureIntegrationTest {

    private static final String BUCKET = "chunk-signature-bucket";
    private static final String SIGNED = "STREAMING-AWS4-HMAC-SHA256-PAYLOAD";
    private static final String MISMATCH = "The request signature we calculated does not match the signature you "
            + "provided. Check your key and signing method.";
    private static final byte[] FIRST = "a".repeat(8192).getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SECOND = "b".repeat(8192).getBytes(StandardCharsets.US_ASCII);
    private static final String CONTENT = "a".repeat(8192) + "b".repeat(8192);
    private static final S3RequestSigner SIGNER = S3RequestSigner.signedAs("test", "test");

    private enum Change {
        SIGNATURE {
            @Override
            void apply(List<Chunk> chunks) {
                chunks.set(0, new Chunk(FIRST, "0".repeat(64)));
            }
        },
        NO_SIGNATURE {
            @Override
            void apply(List<Chunk> chunks) {
                chunks.replaceAll(chunk -> new Chunk(chunk.data(), null));
            }
        },
        DATA {
            @Override
            void apply(List<Chunk> chunks) {
                chunks.set(1, new Chunk(FIRST, chunks.get(1).signature()));
            }
        },
        ORDER {
            @Override
            void apply(List<Chunk> chunks) {
                Collections.swap(chunks, 0, 1);
            }
        },
        LEFT_OUT {
            @Override
            void apply(List<Chunk> chunks) {
                chunks.remove(1);
            }
        };

        abstract void apply(List<Chunk> chunks);
    }

    @BeforeEach
    void createBucket() {
        given().filter(SIGNER).when().put("/" + BUCKET).then().statusCode(200);
    }

    @Test
    void signedChunksAreStored() throws Exception {
        String path = "/" + BUCKET + "/signed";
        Map<String, String> headers = headers(SIGNED, "PUT", path);
        put(path, headers, S3ChunkedBody.ofHeaders(headers, "test", FIRST, SECOND).bytes()).statusCode(200);
        assertStored(path);
    }

    @ParameterizedTest
    @EnumSource(Change.class)
    void anObjectWhoseChunksAreNotTheSignedOnesIsNotStored(Change change) throws Exception {
        String path = "/" + BUCKET + "/altered-" + change;
        Map<String, String> headers = headers(SIGNED, "PUT", path);
        S3ChunkedBody body = S3ChunkedBody.ofHeaders(headers, "test", FIRST, SECOND);
        change.apply(body.chunks());
        assertMismatch(put(path, headers, body.bytes()));
        assertAbsent(path);
    }

    @Test
    void anObjectStaysAsItWasWhenOnlyTheLastChunkSentOverItIsAltered() throws Exception {
        String path = "/" + BUCKET + "/overwritten";
        Map<String, String> headers = headers(SIGNED, "PUT", path);
        put(path, headers, S3ChunkedBody.ofHeaders(headers, "test", FIRST, SECOND).bytes()).statusCode(200);

        S3ChunkedBody body = S3ChunkedBody.ofHeaders(headers, "test", SECOND, FIRST);
        body.chunks().set(2, new Chunk(new byte[0], "0".repeat(64)));
        assertMismatch(put(path, headers, body.bytes()));
        assertStored(path);
    }

    @Test
    void aPartWhoseChunksAreNotTheSignedOnesIsNotStored() throws Exception {
        String path = "/" + BUCKET + "/parts";
        String uploadId = given().filter(SIGNER).when().post(path + "?uploads").then().statusCode(200)
                .extract().path("InitiateMultipartUploadResult.UploadId");
        String part = path + "?partNumber=1&uploadId=" + uploadId;
        Map<String, String> headers = headers(SIGNED, "PUT", part);
        S3ChunkedBody body = S3ChunkedBody.ofHeaders(headers, "test", FIRST, SECOND);
        Change.DATA.apply(body.chunks());
        assertMismatch(put(part, headers, body.bytes()));
        given().filter(SIGNER).when().get(path + "?uploadId=" + uploadId).then().statusCode(200)
                .body("ListPartsResult.Part.size()", equalTo(0));

        put(part, headers, S3ChunkedBody.ofHeaders(headers, "test", FIRST, SECOND).bytes()).statusCode(200);
        given().filter(SIGNER).when().get(path + "?uploadId=" + uploadId).then().statusCode(200)
                .body("ListPartsResult.Part.size()", equalTo(1));
    }

    @Test
    void anAnnotationWhoseChunksAreNotTheSignedOnesIsRejected() throws Exception {
        String path = "/" + BUCKET + "/annotated";
        given().filter(SIGNER).body("object").when().put(path).then().statusCode(200);
        String annotation = path + "?annotation&annotationName=labels";
        Map<String, String> headers = headers(SIGNED, "PUT", annotation);
        S3ChunkedBody body = S3ChunkedBody.ofHeaders(headers, "test",
                "{\"a\": \"b\"}".getBytes(StandardCharsets.US_ASCII));
        put(annotation, headers, body.bytes()).statusCode(200);
        body.chunks().set(0, new Chunk("{\"a\": \"c\"}".getBytes(StandardCharsets.US_ASCII),
                body.chunks().getFirst().signature()));
        assertMismatch(put(annotation, headers, body.bytes()));
    }

    @Test
    void aTrailerIsStoredOnlyAsItIsSigned() throws Exception {
        String path = "/" + BUCKET + "/trailer";
        Map<String, String> trailer = Map.of("x-amz-trailer", "x-amz-checksum-crc32");
        Map<String, String> headers = SIGNER.withContentSha256("STREAMING-AWS4-HMAC-SHA256-PAYLOAD-TRAILER")
                .headersFor("PUT", uri(path), trailer, new byte[0]);
        headers.putAll(trailer);
        byte[] hello = "hello".getBytes(StandardCharsets.US_ASCII);
        S3ChunkedBody body = S3ChunkedBody.ofHeaders(headers, "test", hello)
                .signTrailer("x-amz-checksum-crc32", "NhCmhg==");
        assertMismatch(put(path, headers, body.bytes("x-amz-checksum-crc32:NhCmhg==")));
        assertMismatch(put(path, headers, body.bytes("x-amz-checksum-crc32:NhCmhg==",
                "x-amz-trailer-signature:" + "0".repeat(64))));
        assertMismatch(put(path, headers, body.bytes("x-amz-trailer-signature:" + body.trailerSignature())));
        assertAbsent(path);

        put(path, headers, body.bytes("x-amz-checksum-crc32:NhCmhg==",
                "x-amz-trailer-signature:" + body.trailerSignature())).statusCode(200);
        given().filter(SIGNER).when().get(path).then().statusCode(200).body(equalTo("hello"));
    }

    @Test
    void theChunksOfASigV4aRequestAreCheckedToo() throws Exception {
        String path = "/" + BUCKET + "/sigv4a";
        Map<String, String> headers = S3SigV4aRequestSigner.signedAs("test", "test")
                .withContentSha256("STREAMING-AWS4-ECDSA-P256-SHA256-PAYLOAD")
                .headersFor("PUT", uri(path), new byte[0]);
        S3ChunkedBody altered = S3ChunkedBody.ofHeaders(headers, "test", FIRST, SECOND);
        Change.DATA.apply(altered.chunks());
        assertMismatch(put(path, headers, altered.bytes()));
        assertAbsent(path);

        put(path, headers, S3ChunkedBody.ofHeaders(headers, "test", FIRST, SECOND).bytes()).statusCode(200);
        assertStored(path);
    }

    @Test
    void theChunksOfAPresignedUploadFollowTheSignatureOfItsQuery() throws Exception {
        String path = "/" + BUCKET + "/presigned";
        String query = SIGNER.withContentSha256(SIGNED).presignedQuery("PUT", uri(path), 300);
        Map<String, String> headers = Map.of("x-amz-content-sha256", SIGNED);
        S3ChunkedBody altered = S3ChunkedBody.ofPresignedQuery(query, "test", FIRST, SECOND);
        Change.DATA.apply(altered.chunks());
        assertMismatch(put(path + "?" + query, headers, altered.bytes()));
        assertAbsent(path);

        put(path + "?" + query, headers, S3ChunkedBody.ofPresignedQuery(query, "test", FIRST, SECOND).bytes())
                .statusCode(200);
        assertStored(path);
    }

    @Test
    void aPresignedQueryThatDeclaresTheSignedChunksHasThemChecked() throws Exception {
        String path = "/" + BUCKET + "/presigned-query";
        String query = SIGNER.withContentSha256(SIGNED)
                .presignedQuery("PUT", uri(path + "?X-Amz-Content-Sha256=" + SIGNED), 300);
        S3ChunkedBody altered = S3ChunkedBody.ofPresignedQuery(query, "test", FIRST, SECOND);
        Change.DATA.apply(altered.chunks());
        assertMismatch(putWithoutHeaders(path + "?" + query, altered.bytes()));
        assertAbsent(path);

        putWithoutHeaders(path + "?" + query, S3ChunkedBody.ofPresignedQuery(query, "test", FIRST, SECOND).bytes())
                .statusCode(200);
        assertStored(path);
    }

    private static ValidatableResponse putWithoutHeaders(String path, byte[] body) {
        return given().urlEncodingEnabled(false).body(body).when().put(path).then();
    }

    private static URI uri(String path) {
        return URI.create("http://localhost:" + RestAssured.port + path);
    }

    private static Map<String, String> headers(String payloadHash, String method, String path) throws Exception {
        return SIGNER.withContentSha256(payloadHash).headersFor(method, uri(path), new byte[0]);
    }

    private static ValidatableResponse put(String path, Map<String, String> headers, byte[] body) {
        return given().urlEncodingEnabled(false).headers(headers).header("Content-Encoding", "aws-chunked").body(body)
                .when().put(path).then();
    }

    private static void assertMismatch(ValidatableResponse response) {
        response.statusCode(403)
                .body("Error.Code", equalTo("SignatureDoesNotMatch"))
                .body("Error.Message", equalTo(MISMATCH));
    }

    private static void assertStored(String path) {
        given().filter(SIGNER).when().get(path).then().statusCode(200).body(equalTo(CONTENT));
    }

    private static void assertAbsent(String path) {
        given().filter(SIGNER).when().get(path).then().statusCode(404).body("Error.Code", equalTo("NoSuchKey"));
    }
}
