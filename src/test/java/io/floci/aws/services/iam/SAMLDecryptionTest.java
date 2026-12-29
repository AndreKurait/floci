package io.floci.aws.services.iam;

import io.floci.aws.core.common.XmlParser;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.w3c.dom.Element;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.util.Arrays;
import java.util.List;

import static io.floci.aws.services.iam.EncryptedAssertion.XENC;
import static io.floci.aws.services.iam.EncryptedAssertion.XENC11;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The algorithms the IAM user guide lists for encrypted assertions, and nothing else. */
class SAMLDecryptionTest {

    private static final String ASSERTION = "<saml:Assertion xmlns:saml=\"" + SAMLAssertionVerifier.SAML
            + "\" ID=\"_a\"><saml:Issuer>Zoë &amp; Co</saml:Issuer></saml:Assertion>";
    private static KeyPair keys;
    private static KeyPair others;

    @BeforeAll
    static void makeKeys() {
        keys = EncryptedAssertion.keyPair();
        others = EncryptedAssertion.keyPair();
    }

    @ParameterizedTest
    @CsvSource({XENC + "aes128-cbc, 16", XENC + "aes256-cbc, 32", XENC11 + "aes128-gcm, 16", XENC11 + "aes256-gcm, 32"})
    void everyListedContentEncryptionIsRead(String algorithm, int keyBytes) throws Exception {
        assertOpens(EncryptedAssertion.forKey(keys.getPublic()).content(algorithm, keyBytes));
    }

    /** The defaults of both identifiers are SHA-1; rsa-oaep-mgf1p has no mask digest to name. */
    @ParameterizedTest
    @CsvSource({XENC + "rsa-oaep-mgf1p, , ", XENC + "rsa-oaep-mgf1p, SHA-1, ", XENC + "rsa-oaep-mgf1p, SHA-256, ",
            XENC11 + "rsa-oaep, , ", XENC11 + "rsa-oaep, SHA-256, SHA-256", XENC11 + "rsa-oaep, SHA-384, SHA-1",
            XENC11 + "rsa-oaep, SHA-512, SHA-512"})
    void everyDigestOfRsaOaepIsRead(String algorithm, String digest, String maskDigest) throws Exception {
        assertOpens(EncryptedAssertion.forKey(keys.getPublic()).transport(algorithm, digest, maskDigest));
        assertOpens(EncryptedAssertion.forKey(keys.getPublic()).transport(algorithm, digest, maskDigest)
                .label("a label").withKeyBeside());
    }

    @Test
    void theFirstKeyThatOpensItIsTaken() throws Exception {
        String encrypted = EncryptedAssertion.forKey(keys.getPublic()).element(ASSERTION);

        assertEquals("Zoë & Co", open(encrypted, others.getPrivate(), keys.getPrivate()).getTextContent());
        assertThrows(GeneralSecurityException.class, () -> open(encrypted, others.getPrivate()));
        assertThrows(GeneralSecurityException.class, () -> open(encrypted));
    }

    @Test
    void anotherEncryptionIsNotRead() {
        EncryptedAssertion listed = EncryptedAssertion.forKey(keys.getPublic());

        for (EncryptedAssertion other : List.of(listed.content(XENC + "aes192-cbc", 24),
                listed.content(XENC11 + "aes256-gcm", 16), listed.transport(XENC + "rsa-1_5", null, null))) {
            assertThrows(GeneralSecurityException.class,
                    () -> open(other.element(ASSERTION), keys.getPrivate()), other.toString());
        }
    }

    @Test
    void contentThatWasChangedIsNotRead() {
        String encrypted = EncryptedAssertion.forKey(keys.getPublic()).element(ASSERTION);
        int last = encrypted.lastIndexOf("<xenc:CipherValue>") + "<xenc:CipherValue>".length();
        String changed = encrypted.substring(0, last) + (encrypted.charAt(last) == 'A' ? 'B' : 'A')
                + encrypted.substring(last + 1);

        assertThrows(GeneralSecurityException.class, () -> open(changed, keys.getPrivate()));
    }

    /** The namespace is the response's, as an identity provider that encrypts a part of its document writes it. */
    @Test
    void aNamespaceDeclaredAroundTheAssertionCounts() throws Exception {
        String declaration = " xmlns:saml=\"" + SAMLAssertionVerifier.SAML + "\"";
        EncryptedAssertion encryption = EncryptedAssertion.forKey(keys.getPublic());

        assertOpens(encryption, ASSERTION.replace(declaration, ""));

        String unprefixed = ASSERTION.replace(declaration, "").replace("saml:", "");
        String around = encryption.element(unprefixed).replaceFirst("<saml:EncryptedAssertion",
                "$0" + declaration.replace(":saml=", "="));
        assertEquals("Zoë & Co", open(around, keys.getPrivate()).getTextContent());
    }

    /** A signature over every namespace in scope counts those of its own document, not those of the encryption. */
    @Test
    void anAssertionThatHoldsItsNamespacesStandsAlone() throws Exception {
        Element assertion = open(EncryptedAssertion.forKey(keys.getPublic()).element(ASSERTION), keys.getPrivate());

        assertSame(assertion, assertion.getOwnerDocument().getDocumentElement());
    }

    @Test
    void contentThatIsNotOneAssertionIsNotRead() {
        for (String content : List.of("", "text", "<saml:Issuer/>", ASSERTION + ASSERTION,
                "</context><other/>", "<!DOCTYPE a [<!ENTITY b \"c\">]>" + ASSERTION)) {
            assertThrows(Exception.class, () -> open(
                    EncryptedAssertion.forKey(keys.getPublic()).element(content), keys.getPrivate()), content);
        }
    }

    private static void assertOpens(EncryptedAssertion encryption) throws Exception {
        assertOpens(encryption, ASSERTION);
    }

    private static void assertOpens(EncryptedAssertion encryption, String assertion) throws Exception {
        assertEquals("Zoë & Co", open(encryption.element(assertion), keys.getPrivate()).getTextContent());
    }

    /** The assertion the response's encrypted element holds. */
    private static Element open(String encrypted, PrivateKey... held) throws Exception {
        Element response = XmlParser.parseDocument("<samlp:Response xmlns:samlp=\"urn:oasis:names:tc:SAML:2.0:protocol\""
                + " xmlns:saml=\"" + SAMLAssertionVerifier.SAML + "\">" + encrypted + "</samlp:Response>")
                .getDocumentElement();
        Element assertion = SAMLDecryption.open((Element) response.getFirstChild(), Arrays.asList(held));
        assertEquals("_a", assertion.getAttribute("ID"));
        return assertion;
    }
}
