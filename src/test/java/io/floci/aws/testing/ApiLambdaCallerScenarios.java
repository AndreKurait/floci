package io.floci.aws.testing;

import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.PublishedFunction.Grant;
import io.restassured.path.xml.XmlPath;

/**
 * What decides where an integration invokes its function as whoever signed the request: the caller's own policies, and
 * those of the session it signed with. Whoever cannot be verified is refused.
 */
public abstract class ApiLambdaCallerScenarios extends ApiLambdaPermissionScenarios {

    /** The credentials that have an integration invoke as its caller. */
    protected static final String CALLER = "arn:aws:iam::*:user/*";

    /** The user or the role a scenario makes. */
    protected String callerName = EnforcementFixtures.uniqueName("api-caller");

    protected ApiLambdaCallerScenarios(String owner, int allowed, int invocations) {
        super(owner, allowed, invocations);
    }

    /** Calls the API with a request {@code key} signs, and with its session token if it has one. */
    protected abstract void signedInvoke(Target target, SignedSession key, int status) throws Exception;

    /** A user of {@code account} needs its own policy, and for a function of another account a grant there. */
    protected void userDecides(String account, Target target) throws Exception {
        SignedSession user = createUser(account);
        signedInvoke(target, user, 500);
        putUserPolicy(account, allows(target));
        if (!account.equals(target.function().owner())) {
            signedInvoke(target, user, 500);
            target.function().allow("caller",
                    new Grant(LIVE, "arn:aws:iam::" + account + ":user/" + callerName, null, null));
        }
        signedInvoke(target, new SignedSession(user.accessKeyId(), "invalid-secret", null), 500);
        signedInvoke(target, new SignedSession(user.accessKeyId(), user.secretAccessKey(), ""), 500);
        verifyInvocations(target, 0);
        signedInvoke(target, user, allowed);
        verifyInvocations(target, invocations);
        putUserPolicy(account, denies(target));
        signedInvoke(target, user, 500);
        verifyInvocations(target, invocations);
    }

    /** A session needs its token, and is refused what its session policy or its role's policy denies. */
    protected void sessionDecides(Target target) throws Exception {
        String role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), owner, "/caller-path/", callerName,
                allows(target));
        signedInvoke(target, assumeWithPolicy(role, denies(target)), 500);
        SignedSession session = EnforcementFixtures.assumeRoleForSigning(baseUri.getPort(), role, "caller-session");
        for (String token : new String[]{null, "invalid-token"}) {
            signedInvoke(target, new SignedSession(session.accessKeyId(), session.secretAccessKey(), token), 500);
        }
        verifyInvocations(target, 0);
        signedInvoke(target, session, allowed);
        verifyInvocations(target, invocations);
        putRolePolicy(callerName, denies(target));
        signedInvoke(target, session, 500);
        verifyInvocations(target, invocations);
    }

    protected SignedSession createUser(String account) {
        UserCredentials key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(),
                EnforcementFixtures.auth(account, "iam"), callerName);
        return new SignedSession(key.accessKeyId(), key.secretAccessKey(), null);
    }

    protected void putUserPolicy(String account, String policy) {
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), EnforcementFixtures.auth(account, "iam"), callerName,
                "invoke", policy);
    }

    private SignedSession assumeWithPolicy(String role, String policy) {
        XmlPath credentials = EnforcementFixtures.query(baseUri.getPort(), EnforcementFixtures.auth(owner, "sts"),
                "AssumeRole", "RoleArn", role, "RoleSessionName", "caller-session", "Policy", policy)
                .statusCode(200).extract().xmlPath();
        String prefix = "AssumeRoleResponse.AssumeRoleResult.Credentials.";
        return new SignedSession(credentials.getString(prefix + "AccessKeyId"),
                credentials.getString(prefix + "SecretAccessKey"), credentials.getString(prefix + "SessionToken"));
    }
}
