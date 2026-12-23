package io.floci.aws.services.ec2;

import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InstanceIdentitySignatureTest {

    private static final String DOCUMENT = "{\"accountId\":\"111122223333\",\"instanceId\":\"i-0123456789abcdef0\"}";

    private final InstanceIdentitySignature signatures = new InstanceIdentitySignature();

    @Test
    void aSignatureIsOfItsOwnDocumentOnly() {
        String signature = signatures.of(DOCUMENT);

        assertTrue(signatures.matches(DOCUMENT, signature));
        assertFalse(signatures.matches(DOCUMENT.replace("i-0123456789abcdef0", "i-0fedcba9876543210"), signature));
        assertFalse(signatures.matches(DOCUMENT + " ", signature));
        assertFalse(signatures.matches(null, signature));
    }

    @Test
    void aSignatureWrappedInLinesIsTheSame() {
        String wrapped = Base64.getMimeEncoder().encodeToString(Base64.getDecoder().decode(signatures.of(DOCUMENT)));

        assertTrue(wrapped.contains("\r\n"));
        assertTrue(signatures.matches(DOCUMENT, wrapped + "\n"));
    }

    @Test
    void whatThisKeyDidNotSignIsNoSignature() {
        String signature = signatures.of(DOCUMENT);
        String foreign = new InstanceIdentitySignature().of(DOCUMENT);
        String changed = (signature.charAt(0) == 'A' ? 'B' : 'A') + signature.substring(1);

        for (String other : List.of(foreign, changed, signature.substring(4), "", "AAAA", "not base64!")) {
            assertFalse(signatures.matches(DOCUMENT, other), other);
        }
        assertFalse(signatures.matches(DOCUMENT, null));
    }
}
