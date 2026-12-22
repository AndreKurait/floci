package io.floci.aws.testing;

import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;

/** Callers for tests that call a service's operations directly, with nothing checked of them. */
public final class TestCallers {

    /** The account's root key, which IAM enforcement allows everything. */
    public static final Caller SIGNER = Caller.signer(EnforcementFixtures.auth("test", "secretsmanager"));

    private TestCallers() {
    }
}
