package io.floci.aws.services.elbv2;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Seals what a load balancer gives a client to bring back, so that the client can neither read nor change it. The key is
 * made for the instance, so nothing another one sealed, such as one before a restart, opens.
 */
final class ElbV2ClientSeal {

    private static final int NONCE_BYTES = 12;
    private static final int TAG_BYTES = 16;

    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;

    ElbV2ClientSeal() {
        byte[] secret = new byte[32];
        random.nextBytes(secret);
        key = new SecretKeySpec(secret, "AES");
    }

    /** {@code text} as a URL-safe value that opens for the same {@code scope} alone. */
    String seal(String scope, String text) {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BYTES * 8, nonce));
            cipher.updateAAD(scope.getBytes(StandardCharsets.UTF_8));
            byte[] encrypted = cipher.doFinal(text.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    ByteBuffer.allocate(nonce.length + encrypted.length).put(nonce).put(encrypted).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("The JDK cannot seal a value for a load balancer's client", e);
        }
    }

    /** The text {@code value} was sealed from for {@code scope}, or null for a value that was not, or was changed. */
    String open(String scope, String value) {
        try {
            byte[] encoded = Base64.getUrlDecoder().decode(value);
            if (encoded.length < NONCE_BYTES + TAG_BYTES) {
                return null;
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BYTES * 8, encoded, 0, NONCE_BYTES));
            cipher.updateAAD(scope.getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(encoded, NONCE_BYTES, encoded.length - NONCE_BYTES),
                    StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException notSealedHere) {
            // Stale, malformed or changed by the client.
            return null;
        }
    }
}
