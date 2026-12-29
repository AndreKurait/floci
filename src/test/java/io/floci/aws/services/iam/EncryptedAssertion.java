package io.floci.aws.services.iam;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.MGF1ParameterSpec;
import java.util.Arrays;
import java.util.Base64;

/**
 * An assertion as an identity provider encrypts it for a service provider's key: SAML's {@code EncryptedAssertion},
 * with an AES key of its own under the public key. The defaults are AES-256 in GCM mode and RSA-OAEP.
 */
record EncryptedAssertion(PublicKey key, String content, int keyBytes, String transport, String digest,
                          String maskDigest, String label, boolean keyBeside) {

    static final String XENC = "http://www.w3.org/2001/04/xmlenc#";
    static final String XENC11 = "http://www.w3.org/2009/xmlenc11#";
    private static final String DS = "http://www.w3.org/2000/09/xmldsig#";
    private static final SecureRandom RANDOM = new SecureRandom();

    static EncryptedAssertion forKey(PublicKey key) {
        return new EncryptedAssertion(key, XENC11 + "aes256-gcm", 32, XENC + "rsa-oaep-mgf1p", null, null, null, false);
    }

    EncryptedAssertion content(String algorithm, int keyBytes) {
        return new EncryptedAssertion(key, algorithm, keyBytes, transport, digest, maskDigest, label, keyBeside);
    }

    /** With the key under {@code algorithm}, the digests by the names Java has for them, null for leaving them out. */
    EncryptedAssertion transport(String algorithm, String digest, String maskDigest) {
        return new EncryptedAssertion(key, content, keyBytes, algorithm, digest, maskDigest, label, keyBeside);
    }

    EncryptedAssertion label(String label) {
        return new EncryptedAssertion(key, content, keyBytes, transport, digest, maskDigest, label, keyBeside);
    }

    /** With the encrypted key beside the encrypted content, not in its {@code KeyInfo}. */
    EncryptedAssertion withKeyBeside() {
        return new EncryptedAssertion(key, content, keyBytes, transport, digest, maskDigest, label, true);
    }

    static KeyPair keyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The key as an identity provider gives it to upload. */
    static String pem(KeyPair keys) {
        return "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, new byte[] {'\n'})
                .encodeToString(keys.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n";
    }

    /** The response that carries {@code assertion}, a request's {@code SAMLAssertion}, encrypted. */
    String response(String assertion) {
        return response(assertion, "");
    }

    /** The same, with {@code beside} after the encrypted assertion. */
    String response(String assertion, String beside) {
        String xml = "<samlp:Response xmlns:samlp=\"urn:oasis:names:tc:SAML:2.0:protocol\""
                + " xmlns:saml=\"urn:oasis:names:tc:SAML:2.0:assertion\">"
                + element(new String(Base64.getDecoder().decode(assertion), StandardCharsets.UTF_8)) + beside
                + "</samlp:Response>";
        return Base64.getEncoder().encodeToString(xml.getBytes(StandardCharsets.UTF_8));
    }

    String element(String assertionXml) {
        try {
            byte[] contentKey = random(keyBytes);
            String encryptedKey = "<xenc:EncryptedKey><xenc:EncryptionMethod Algorithm=\"" + transport + "\">"
                    + (label == null ? "" : "<xenc:OAEPparams>" + base64(label.getBytes(StandardCharsets.UTF_8))
                            + "</xenc:OAEPparams>")
                    + (digest == null ? "" : "<ds:DigestMethod Algorithm=\"" + digestId() + "\"/>")
                    + (maskDigest == null ? "" : "<xenc11:MGF xmlns:xenc11=\"" + XENC11 + "\" Algorithm=\"" + XENC11
                            + "mgf1" + maskDigest.toLowerCase().replace("-", "") + "\"/>")
                    + "</xenc:EncryptionMethod>" + cipherData(wrap(contentKey)) + "</xenc:EncryptedKey>";
            return "<saml:EncryptedAssertion xmlns:xenc=\"" + XENC + "\" xmlns:ds=\"" + DS + "\"><xenc:EncryptedData"
                    + " Type=\"" + XENC + "Element\"><xenc:EncryptionMethod Algorithm=\"" + content + "\"/>"
                    + (keyBeside ? "" : "<ds:KeyInfo>" + encryptedKey + "</ds:KeyInfo>")
                    + cipherData(encrypt(contentKey, assertionXml.getBytes(StandardCharsets.UTF_8)))
                    + "</xenc:EncryptedData>" + (keyBeside ? encryptedKey : "") + "</saml:EncryptedAssertion>";
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private String digestId() {
        return switch (digest) {
            case "SHA-1" -> DS + "sha1";
            case "SHA-384" -> "http://www.w3.org/2001/04/xmldsig-more#sha384";
            default -> XENC + digest.toLowerCase().replace("-", "");
        };
    }

    private byte[] wrap(byte[] contentKey) throws GeneralSecurityException {
        if (transport.endsWith("rsa-1_5")) {
            Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(Cipher.ENCRYPT_MODE, key);
            return cipher.doFinal(contentKey);
        }
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key, new OAEPParameterSpec(digest == null ? "SHA-1" : digest, "MGF1",
                new MGF1ParameterSpec(maskDigest == null ? "SHA-1" : maskDigest), label == null
                        ? PSource.PSpecified.DEFAULT : new PSource.PSpecified(label.getBytes(StandardCharsets.UTF_8))));
        return cipher.doFinal(contentKey);
    }

    private byte[] encrypt(byte[] contentKey, byte[] plain) throws GeneralSecurityException {
        SecretKeySpec secret = new SecretKeySpec(contentKey, "AES");
        if (content.endsWith("-gcm")) {
            byte[] iv = random(12);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, secret, new GCMParameterSpec(128, iv));
            return joined(iv, cipher.doFinal(plain));
        }
        // XML Encryption's padding, whose bytes before the last are free: not those PKCS#5 would have.
        int padding = 16 - plain.length % 16;
        byte[] padded = joined(plain, new byte[padding]);
        Arrays.fill(padded, plain.length, padded.length - 1, (byte) 0x7F);
        padded[padded.length - 1] = (byte) padding;
        byte[] iv = random(16);
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, secret, new IvParameterSpec(iv));
        return joined(iv, cipher.doFinal(padded));
    }

    private static String cipherData(byte[] value) {
        return "<xenc:CipherData><xenc:CipherValue>" + Base64.getMimeEncoder().encodeToString(value)
                + "</xenc:CipherValue></xenc:CipherData>";
    }

    private static byte[] joined(byte[] first, byte[] second) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(first);
        out.writeBytes(second);
        return out.toByteArray();
    }

    private static byte[] random(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }
}
