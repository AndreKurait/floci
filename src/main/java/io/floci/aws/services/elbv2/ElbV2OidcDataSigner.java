package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.CompactJws;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Signs the {@code x-amzn-oidc-data} header a load balancer adds for a signed-in user: an ES256 JWT of the user's
 * claims whose header names the load balancer as {@code signer}, the client, the issuer and the key, as AWS's
 * does. The key is made for the process, so a token is only good for the process that signed it.
 */
final class ElbV2OidcDataSigner {

    /** How long the token is good for, as AWS issues it: a minute, a new one for every request. */
    static final Duration LIFETIME = Duration.ofSeconds(60);

    private static final String SIGNATURE = "SHA256withECDSAinP1363Format";

    private final ObjectMapper objectMapper;
    private final PrivateKey privateKey;
    private final PublicKey publicKey;
    private final String keyId = UUID.randomUUID().toString();

    ElbV2OidcDataSigner(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair pair = generator.generateKeyPair();
            this.privateKey = pair.getPrivate();
            this.publicKey = pair.getPublic();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("The JDK cannot make an ES256 key", e);
        }
    }

    /** The token for {@code claims}, which gain the {@code exp} and {@code iss} AWS adds. */
    String sign(String loadBalancerArn, String clientId, String issuer, ObjectNode claims, Instant now) {
        long expires = now.plus(LIFETIME).getEpochSecond();
        ObjectNode header = objectMapper.createObjectNode();
        header.put("typ", "JWT");
        header.put("kid", keyId);
        header.put("alg", "ES256");
        header.put("iss", issuer);
        header.put("client", clientId);
        header.put("signer", loadBalancerArn);
        header.put("exp", expires);
        ObjectNode payload = claims.deepCopy();
        payload.put("exp", expires);
        payload.put("iss", issuer);
        return CompactJws.sign(objectMapper.writeValueAsBytes(header), objectMapper.writeValueAsBytes(payload),
                privateKey, SIGNATURE);
    }

    /** The public half of the key, which a test verifies a token against. */
    PublicKey publicKey() {
        return publicKey;
    }

    String keyId() {
        return keyId;
    }
}
