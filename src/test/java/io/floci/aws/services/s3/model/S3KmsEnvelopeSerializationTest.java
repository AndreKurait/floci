package io.floci.aws.services.s3.model;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3KmsEnvelopeSerializationTest {

    private final ObjectMapper mapper = JacksonConfig.isoDateMapper();

    @Test
    void absentEnvelopesKeepLegacyMetadataShape() throws Exception {
        JsonNode object = mapper.valueToTree(new S3Object());
        JsonNode part = mapper.valueToTree(new Part());
        JsonNode upload = mapper.valueToTree(new MultipartUpload());

        assertFalse(object.has("kmsEnvelope"));
        assertFalse(part.has("kmsEnvelope"));
        assertFalse(upload.has("kmsEnvelope"));
        assertTrue(object.has("serverSideEncryption"));
        assertTrue(object.get("serverSideEncryption").isNull());
        assertTrue(part.has("lastModified"));
        assertTrue(part.get("lastModified").isNull());
        assertTrue(upload.has("serverSideEncryption"));
        assertTrue(upload.get("serverSideEncryption").isNull());
        assertNull(mapper.readValue("{\"kmsEnvelope\":null}", S3Object.class).getKmsEnvelope());
        assertNull(mapper.readValue("{\"kmsEnvelope\":null}", Part.class).getKmsEnvelope());
        assertNull(mapper.readValue("{\"kmsEnvelope\":null}", MultipartUpload.class).getKmsEnvelope());
    }

    @Test
    void encryptedEnvelopesRoundTripAcrossAllThreeModels() throws Exception {
        S3KmsEnvelope envelope = new S3KmsEnvelope(1,
                "arn:aws:kms:us-east-1:000000000000:key/storage-key", new byte[]{1, 2, 3},
                Map.of("aws:s3:arn", "arn:aws:s3:::bucket/key"), new byte[8]);
        S3Object object = new S3Object();
        object.setKmsEnvelope(envelope);
        Part part = new Part();
        part.setKmsEnvelope(envelope);
        MultipartUpload upload = new MultipartUpload();
        upload.setKmsEnvelope(envelope);

        assertEnvelope(envelope, mapper.readValue(mapper.writeValueAsBytes(object), S3Object.class).getKmsEnvelope());
        assertEnvelope(envelope, mapper.readValue(mapper.writeValueAsBytes(part), Part.class).getKmsEnvelope());
        assertEnvelope(envelope,
                mapper.readValue(mapper.writeValueAsBytes(upload), MultipartUpload.class).getKmsEnvelope());
    }

    private static void assertEnvelope(S3KmsEnvelope expected, S3KmsEnvelope actual) {
        assertNotNull(actual);
        assertEquals(expected.version(), actual.version());
        assertEquals(expected.keyArn(), actual.keyArn());
        assertArrayEquals(expected.wrappedKey(), actual.wrappedKey());
        assertEquals(expected.encryptionContext(), actual.encryptionContext());
        assertArrayEquals(expected.noncePrefix(), actual.noncePrefix());
    }
}
