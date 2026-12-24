package io.floci.aws.services.elbv2;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ElbV2OidcDataSignerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void theTokenCarriesTheClaimsAndIsSignedWithEs256ByTheSignersKey() throws Exception {
        ElbV2OidcDataSigner signer = new ElbV2OidcDataSigner(MAPPER);
        ObjectNode claims = MAPPER.createObjectNode().put("sub", "user-1").put("email", "user@example.test");

        String token = signer.sign("lb-arn", "client-a", "https://idp.example.test", claims, NOW);

        String[] parts = token.split("\\.");
        JsonNode header = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[0]));
        JsonNode payload = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
        assertEquals("ES256", header.get("alg").asString());
        assertEquals("lb-arn", header.get("signer").asString());
        assertEquals("client-a", header.get("client").asString());
        assertEquals(signer.keyId(), header.get("kid").asString());
        assertEquals("user-1", payload.get("sub").asString());
        assertEquals("https://idp.example.test", payload.get("iss").asString());
        assertEquals(NOW.plus(ElbV2OidcDataSigner.LIFETIME).getEpochSecond(), payload.get("exp").asLong());
        Signature verifier = Signature.getInstance("SHA256withECDSAinP1363Format");
        verifier.initVerify(signer.publicKey());
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertTrue(verifier.verify(Base64.getUrlDecoder().decode(parts[2])));
    }

    @Test
    void anotherSignersKeyDoesNotVerifyTheToken() throws Exception {
        ElbV2OidcDataSigner signer = new ElbV2OidcDataSigner(MAPPER);
        ElbV2OidcDataSigner other = new ElbV2OidcDataSigner(MAPPER);
        String[] parts = signer.sign("lb-arn", "client-a", "iss", MAPPER.createObjectNode().put("sub", "u"), NOW)
                .split("\\.");

        Signature verifier = Signature.getInstance("SHA256withECDSAinP1363Format");
        verifier.initVerify(other.publicKey());
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));

        assertFalse(verifier.verify(Base64.getUrlDecoder().decode(parts[2])));
    }
}
