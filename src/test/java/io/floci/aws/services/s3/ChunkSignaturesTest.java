package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.s3.model.ChecksumAlgorithm;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The two uploads the Amazon S3 User Guide signs step by step, 65 KB of the letter {@code a} in chunks of 64 KB,
 * without and with a signed trailer.
 */
class ChunkSignaturesTest {

    private static final String ACCESS_KEY = "AKIAIOSFODNN7EXAMPLE";
    private static final String SECRET_KEY = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";
    private static final String AMZ_DATE = "20130524T000000Z";
    private static final String SIGNED = "STREAMING-AWS4-HMAC-SHA256-PAYLOAD";
    private static final String SIGNED_WITH_TRAILER = "STREAMING-AWS4-HMAC-SHA256-PAYLOAD-TRAILER";
    private static final String SEED = "4f232c4386841ef735655705268965c44a0e4690baa4adea153f7db9fa80a0a9";
    private static final String TRAILER_SEED = "106e2a8a18243abcf37539882f36619c00e2dfc72633413f02d3b74544bfeb8e";
    private static final String CONTENT = "a".repeat(66560);
    private static final String BODY =
            "10000;chunk-signature=ad80c730a21e5b8d04586a2213dd63b9a0e99e0e2307b0ade35a65485a288648\r\n"
            + "a".repeat(65536) + "\r\n"
            + "400;chunk-signature=0055627c9e194cb4542bae2aa5492e3c1575bbb81b612b7d234b86a503ef5497\r\n"
            + "a".repeat(1024) + "\r\n"
            + "0;chunk-signature=b6c6ea8a5354eaf15b3cb7646744f4275b71ea724fed81ceb9323e279d449df9\r\n\r\n";
    private static final String CHUNKS_BEFORE_TRAILER =
            "10000;chunk-signature=b474d8862b1487a5145d686f57f013e54db672cee1c953b3010fb58501ef5aa2\r\n"
            + "a".repeat(65536) + "\r\n"
            + "400;chunk-signature=1c1344b170168f8e65b41376b44b20fe354e373826ccbbe2c1d40a8cae51e5c7\r\n"
            + "a".repeat(1024) + "\r\n"
            + "0;chunk-signature=2ca2aba2005185cf7159c6277faf83795951dd77a3a99e6e65d5c9f85863f992\r\n";
    private static final String TRAILER_SIGNATURE =
            "x-amz-trailer-signature:d81f82fc3505edab99d459891051a732e8730629a2e4a59689829ca17fe2e435\r\n";

    @Test
    void theUploadOfTheUserGuideVerifies() throws IOException {
        assertEquals(CONTENT, decode(SIGNED, SEED, BODY));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\r\n", "\n\r\n"})
    void theTrailerOfTheUserGuideVerifies(String lineEnd) throws IOException {
        assertEquals(CONTENT, decode(SIGNED_WITH_TRAILER, TRAILER_SEED,
                CHUNKS_BEFORE_TRAILER + "x-amz-checksum-crc32c:sOO8/Q==" + lineEnd + TRAILER_SIGNATURE + "\r\n"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "chunk-signature=ad80 | chunk-signature=bd80",
            ";chunk-signature=ad80c730a21e5b8d04586a2213dd63b9a0e99e0e2307b0ade35a65485a288648 | ''",
            "chunk-signature=0055 | chunk-signature=1055",
            "chunk-signature=b6c6 | chunk-signature=c6c6",
            ";chunk-signature=b6c6ea8a5354eaf15b3cb7646744f4275b71ea724fed81ceb9323e279d449df9 | ''",
            "aaaa | aaab"
    })
    void aBodyOtherThanTheSignedOneDoesNotVerify(String signed, String sent) {
        assertMismatch(SIGNED, SEED, BODY.replaceFirst(signed, sent));
    }

    @Test
    void aBodyOfAnotherRequestDoesNotVerify() {
        assertMismatch(SIGNED, TRAILER_SEED, BODY);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "x-amz-checksum-crc32c:AAAAAA==\r\n" + TRAILER_SIGNATURE + "\r\n",
            "x-amz-checksum-crc32c:sOO8/Q==\r\n\r\n",
            TRAILER_SIGNATURE + "\r\n",
            TRAILER_SIGNATURE + "x-amz-checksum-crc32c:sOO8/Q==\r\n\r\n",
            "x-amz-checksum-crc32c:sOO8/Q==\r\nx-amz-checksum-crc32:AAAAAA==\r\n" + TRAILER_SIGNATURE + "\r\n",
            "x-amz-checksum-crc32c:sOO8/Q==\r\n" + TRAILER_SIGNATURE + "x-amz-checksum-crc32c:AAAAAA==\r\n\r\n",
            "x-amz-checksum-crc32c:sOO8/Q==\r\nx-amz-trailer-signature:\r\n\r\n"
    })
    void aTrailerOtherThanTheSignedOneDoesNotVerify(String trailer) {
        assertMismatch(SIGNED_WITH_TRAILER, TRAILER_SEED, CHUNKS_BEFORE_TRAILER + trailer);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNSIGNED-PAYLOAD", "STREAMING-UNSIGNED-PAYLOAD-TRAILER",
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"})
    void aPayloadWithoutSignedChunksHasNoneToCheck(String payloadHash) {
        assertNull(ChunkSignatures.following(payloadHash, SEED, ACCESS_KEY, SECRET_KEY, AMZ_DATE, "us-east-1"));
    }

    @Test
    void aPayloadWithSignedChunksHasThemChecked() {
        assertNotNull(ChunkSignatures.following(SIGNED, SEED, ACCESS_KEY, SECRET_KEY, AMZ_DATE, "us-east-1"));
        assertNotNull(ChunkSignatures.following("STREAMING-AWS4-ECDSA-P256-SHA256-PAYLOAD", SEED, ACCESS_KEY,
                SECRET_KEY, AMZ_DATE, null));
    }

    private static void assertMismatch(String payloadHash, String seed, String body) {
        AwsException refusal = assertThrows(AwsException.class, () -> decode(payloadHash, seed, body));
        assertEquals("SignatureDoesNotMatch", refusal.getErrorCode());
        assertEquals("The request signature we calculated does not match the signature you provided. "
                + "Check your key and signing method.", refusal.getMessage());
        assertEquals(403, refusal.getHttpStatus());
    }

    private static String decode(String payloadHash, String seed, String body) throws IOException {
        try (AwsChunkedInputStream in = new AwsChunkedInputStream(
                new ByteArrayInputStream(body.getBytes(StandardCharsets.US_ASCII)), ChecksumAlgorithm.CRC32C,
                ChunkSignatures.following(payloadHash, seed, ACCESS_KEY, SECRET_KEY, AMZ_DATE, "us-east-1"))) {
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
        }
    }
}
