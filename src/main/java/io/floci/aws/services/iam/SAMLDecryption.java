package io.floci.aws.services.iam;

import org.jboss.logging.Logger;
import org.w3c.dom.Attr;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.xml.sax.SAXException;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import javax.xml.XMLConstants;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.spec.MGF1ParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the assertion an identity provider encrypted, SAML's {@code EncryptedAssertion}, in the algorithms the IAM
 * user guide lists for a SAML provider: "AES-128", "AES-256" and "RSA-OAEP", with "AES-CBC" and "AES-GCM". An
 * assertion in another one is not read.
 */
final class SAMLDecryption {

    private static final Logger LOG = Logger.getLogger(SAMLDecryption.class);
    private static final String DS = "http://www.w3.org/2000/09/xmldsig#";
    private static final String XENC = "http://www.w3.org/2001/04/xmlenc#";
    private static final String XENC11 = "http://www.w3.org/2009/xmlenc11#";
    private static final int CBC_IV_BYTES = 16;
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;

    /** How the content is encrypted: the length of its AES key, in GCM mode or in CBC mode. */
    private record Content(int keyBytes, boolean gcm) { }

    private static final Map<String, Content> CONTENTS = Map.of(
            XENC + "aes128-cbc", new Content(16, false), XENC + "aes256-cbc", new Content(32, false),
            XENC11 + "aes128-gcm", new Content(16, true), XENC11 + "aes256-gcm", new Content(32, true));

    /** The digests of RSA-OAEP, by the identifiers XML Encryption 1.1 gives them. */
    private static final Map<String, String> DIGESTS = Map.of(DS + "sha1", "SHA-1", XENC + "sha256", "SHA-256",
            "http://www.w3.org/2001/04/xmldsig-more#sha384", "SHA-384", XENC + "sha512", "SHA-512");
    private static final Map<String, String> MASK_DIGESTS = Map.of(XENC11 + "mgf1sha1", "SHA-1",
            XENC11 + "mgf1sha256", "SHA-256", XENC11 + "mgf1sha384", "SHA-384", XENC11 + "mgf1sha512", "SHA-512");

    private SAMLDecryption() {
    }

    /**
     * What {@code encrypted} holds, read with the first of {@code keys} that opens it. Nothing says yet who made it:
     * the public key it is encrypted with is no secret, so its signature is checked as that of any other assertion.
     *
     * @throws GeneralSecurityException when none of the keys opens it, or its encryption is none of the above
     */
    static Element open(Element encrypted, List<PrivateKey> keys) throws Exception {
        Element data = SAMLXml.child(encrypted, XENC, "EncryptedData");
        Content content = data == null ? null : CONTENTS.get(algorithm(data));
        if (content == null) {
            throw new GeneralSecurityException("the assertion's encryption is not supported");
        }
        // The encrypted key stands in the data's KeyInfo or beside the data, once for each of its recipients.
        List<Element> encryptedKeys = new ArrayList<>(SAMLXml.children(encrypted, XENC, "EncryptedKey"));
        Element keyInfo = SAMLXml.child(data, DS, "KeyInfo");
        if (keyInfo != null) {
            encryptedKeys.addAll(SAMLXml.children(keyInfo, XENC, "EncryptedKey"));
        }
        byte[] cipherText = cipherValue(data);
        for (PrivateKey key : keys) {
            for (Element encryptedKey : encryptedKeys) {
                byte[] plain;
                try {
                    plain = decrypt(content, contentKey(encryptedKey, key), cipherText);
                } catch (GeneralSecurityException e) {
                    LOG.debugv("SAML assertion not opened by one of the provider''s keys: {0}", e.getMessage());
                    continue;
                }
                return parse(new String(plain, StandardCharsets.UTF_8), encrypted);
            }
        }
        throw new GeneralSecurityException("none of the provider's private keys opens the assertion");
    }

    /** The AES key {@code encryptedKey} carries for the holder of {@code key}, under RSA-OAEP. */
    private static byte[] contentKey(Element encryptedKey, PrivateKey key) throws GeneralSecurityException {
        Element method = SAMLXml.child(encryptedKey, XENC, "EncryptionMethod");
        String algorithm = algorithm(encryptedKey);
        String maskDigest;
        if ((XENC + "rsa-oaep-mgf1p").equals(algorithm)) {
            maskDigest = "SHA-1";
        } else if ((XENC11 + "rsa-oaep").equals(algorithm)) {
            maskDigest = named(SAMLXml.child(method, XENC11, "MGF"), MASK_DIGESTS);
        } else {
            throw new GeneralSecurityException("the key's encryption is not supported");
        }
        String digest = named(SAMLXml.child(method, DS, "DigestMethod"), DIGESTS);
        Element label = SAMLXml.child(method, XENC, "OAEPparams");
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new OAEPParameterSpec(digest, "MGF1", new MGF1ParameterSpec(maskDigest),
                label == null ? PSource.PSpecified.DEFAULT : new PSource.PSpecified(bytes(label))));
        return cipher.doFinal(cipherValue(encryptedKey));
    }

    /** The digest {@code method} names, SHA-1 where the element is left out, as XML Encryption has it. */
    private static String named(Element method, Map<String, String> digests) throws GeneralSecurityException {
        String digest = method == null ? "SHA-1" : digests.get(method.getAttribute("Algorithm"));
        if (digest == null) {
            throw new GeneralSecurityException("the key's digest is not supported");
        }
        return digest;
    }

    /** The content, which the initialization vector stands in front of. */
    private static byte[] decrypt(Content content, byte[] key, byte[] cipherText) throws GeneralSecurityException {
        int ivBytes = content.gcm() ? GCM_IV_BYTES : CBC_IV_BYTES;
        if (key.length != content.keyBytes() || cipherText.length <= ivBytes) {
            throw new GeneralSecurityException("the key or the content has another length than its encryption");
        }
        SecretKeySpec secret = new SecretKeySpec(key, "AES");
        if (content.gcm()) {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, secret, new GCMParameterSpec(GCM_TAG_BITS, cipherText, 0, ivBytes));
            return cipher.doFinal(cipherText, ivBytes, cipherText.length - ivBytes);
        }
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, secret, new IvParameterSpec(cipherText, 0, ivBytes));
        byte[] padded = cipher.doFinal(cipherText, ivBytes, cipherText.length - ivBytes);
        // XML Encryption's padding: its last byte says how long it is, the others may be anything.
        int padding = padded.length == 0 ? 0 : padded[padded.length - 1];
        if (padding < 1 || padding > CBC_IV_BYTES) {
            throw new GeneralSecurityException("the content's padding is wrong");
        }
        return Arrays.copyOf(padded, padded.length - padding);
    }

    /**
     * The assertion of the decrypted text. Text that holds its own namespaces is read as a document of its own, as the
     * identity provider signed it: a signature may count every namespace in scope. Other text is read with those
     * declared around {@code encrypted}.
     */
    private static Element parse(String text, Element encrypted) throws Exception {
        try {
            Element root = SAMLXml.document(text).getDocumentElement();
            if (SAMLAssertionVerifier.SAML.equals(root.getNamespaceURI()) && "Assertion".equals(root.getLocalName())) {
                return root;
            }
        } catch (SAXException e) {
            LOG.debugv("SAML assertion read with the namespaces around it: {0}", e.getMessage());
        }
        StringBuilder context = new StringBuilder("<context");
        declarationsAround(encrypted).forEach((name, value) -> context.append(' ').append(name).append("=\"")
                .append(value.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")).append('"'));
        Element root = SAMLXml.document(context.append('>').append(text).append("</context>").toString())
                .getDocumentElement();
        List<Element> assertions = SAMLXml.children(root, SAMLAssertionVerifier.SAML, "Assertion");
        if (assertions.size() != 1) {
            throw new GeneralSecurityException("the encrypted content is not one assertion");
        }
        return assertions.get(0);
    }

    /** The namespace declarations in scope at {@code element}, those nearer to it first in saying. */
    private static Map<String, String> declarationsAround(Element element) {
        Map<String, String> declarations = new LinkedHashMap<>();
        for (Node node = element; node instanceof Element; node = node.getParentNode()) {
            NamedNodeMap attributes = node.getAttributes();
            for (int i = 0; i < attributes.getLength(); i++) {
                Attr attribute = (Attr) attributes.item(i);
                if (XMLConstants.XMLNS_ATTRIBUTE_NS_URI.equals(attribute.getNamespaceURI())) {
                    declarations.putIfAbsent(attribute.getName(), attribute.getValue());
                }
            }
        }
        return declarations;
    }

    private static String algorithm(Element encrypted) {
        Element method = SAMLXml.child(encrypted, XENC, "EncryptionMethod");
        return method == null ? "" : method.getAttribute("Algorithm");
    }

    private static byte[] cipherValue(Element encrypted) throws GeneralSecurityException {
        Element value = SAMLXml.child(SAMLXml.child(encrypted, XENC, "CipherData"), XENC, "CipherValue");
        if (value == null) {
            throw new GeneralSecurityException("the cipher value is missing");
        }
        return bytes(value);
    }

    private static byte[] bytes(Element base64) {
        return Base64.getMimeDecoder().decode(base64.getTextContent());
    }
}
