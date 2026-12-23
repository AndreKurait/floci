package io.floci.aws.services.ec2;

import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.SignatureException;
import java.util.Base64;

/**
 * Signs the instance identity documents the metadata service serves, and tells one it signed from any other text. The
 * signature is "a base64-encoded SHA256 hash of the instance identity document that is encrypted using an RSA key pair"
 * (https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/verify-iid.html).
 *
 * <p>The key is made at its first use and never leaves the process: an instance reads its document and the signature
 * anew when it needs them after a restart.
 */
@ApplicationScoped
public class InstanceIdentitySignature {

    private static final Logger LOG = Logger.getLogger(InstanceIdentitySignature.class);
    private static final String ALGORITHM = "SHA256withRSA";

    private KeyPair keys;

    public String of(String document) {
        try {
            Signature signature = Signature.getInstance(ALGORITHM);
            signature.initSign(keys().getPrivate());
            signature.update(document.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(signature.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not sign an instance identity document", e);
        }
    }

    /** Whether {@code signature} is one {@link #of} gave for {@code document}, which may have been wrapped in lines. */
    public boolean matches(String document, String signature) {
        if (document == null || signature == null) {
            return false;
        }
        try {
            Signature verifier = Signature.getInstance(ALGORITHM);
            verifier.initVerify(keys().getPublic());
            verifier.update(document.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(Base64.getDecoder().decode(signature.replaceAll("\\s", "")));
        } catch (SignatureException | IllegalArgumentException e) {
            LOG.debugv("Not a signature of an instance identity document: {0}", e.getMessage());
            return false;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not check an instance identity document", e);
        }
    }

    private synchronized KeyPair keys() throws GeneralSecurityException {
        if (keys == null) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            keys = generator.generateKeyPair();
        }
        return keys;
    }
}
