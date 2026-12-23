package io.floci.aws.services.iam;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.VerifiedRequestCredential;
import io.floci.aws.services.iam.model.SessionCredential;

/** Reads the complete IAM session, retaining the request context's credential-mutation checks. */
public final class VerifiedIamSession {

    private VerifiedIamSession() {
    }

    public static SessionCredential from(RequestContext context) {
        VerifiedRequestCredential credential = context.getVerifiedSession();
        return credential instanceof SessionCredential session ? session : null;
    }
}
