package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** A version stored under the name its key had before the field was renamed still reads its key. */
class SecretVersionStoredKeyNameTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void aVersionStoredUnderEncryptionKeyArnReadsItsKey() throws Exception {
        SecretVersion version = MAPPER.readValue("{\"versionId\":\"v1\",\"encryptionKeyArn\":"
                + "\"arn:aws:kms:us-east-1:000000000000:key/old\"}", SecretVersion.class);

        assertEquals("arn:aws:kms:us-east-1:000000000000:key/old", version.getKmsKey());
        assertNull(version.getPreviousKmsKey());
    }

    @Test
    void aVersionStoredUnderKmsKeyReadsItsKey() throws Exception {
        SecretVersion version = MAPPER.readValue("{\"versionId\":\"v2\",\"kmsKey\":"
                + "\"arn:aws:kms:us-east-1:000000000000:key/new\"}", SecretVersion.class);

        assertEquals("arn:aws:kms:us-east-1:000000000000:key/new", version.getKmsKey());
    }
}
