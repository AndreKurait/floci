package io.floci.aws.services.iam;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.VerifiedRequestCredential;
import io.floci.aws.services.iam.model.SessionCredential;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class VerifiedIamSessionTest {

    @Test
    void retainsTheFullSessionAndRechecksCredentialMutation() {
        RequestContext context = new RequestContext();
        SessionCredential session = new SessionCredential();
        session.setSecretAccessKey("verified-secret");
        session.setSessionToken("verified-token");
        context.setVerifiedSession(session, "verified-secret", "verified-token");

        assertSame(session, VerifiedIamSession.from(context));
        session.setSecretAccessKey("rotated-secret");
        assertNull(VerifiedIamSession.from(context));
        session.setSecretAccessKey("verified-secret");
        session.setSessionToken("rotated-token");
        assertNull(VerifiedIamSession.from(context));
        session.setSessionToken("verified-token");
        assertSame(session, VerifiedIamSession.from(context));
    }

    @Test
    void anotherCredentialTypeCannotBecomeAnIamSession() {
        RequestContext context = new RequestContext();
        ForeignCredential credential = new ForeignCredential("secret", "token");
        context.setVerifiedSession(credential, "secret", "token");

        assertSame(credential, context.getVerifiedSession());
        assertNull(VerifiedIamSession.from(context));
    }

    private record ForeignCredential(String getSecretAccessKey, String getSessionToken)
            implements VerifiedRequestCredential {
    }
}
