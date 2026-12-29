package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Who has to be allowed the customer managed key a stack gives its resource: the stack's own role or, without one, the
 * caller of the operation, whether an IAM user, a federated user or a role session, each with the session policy it
 * signed with. A request signed as the account's root may do anything, so a refusal is the identity's own.
 */
abstract class StackKeyCallerContract extends CloudFormationEnforcementFixture {

    enum Identity { USER, FEDERATED_USER, ROLE_SESSION, STACK_ROLE }

    /** All an identity needs but the key. */
    private final String others;
    private final String everything;

    StackKeyCallerContract(String... actions) {
        others = String.join(",", STACKS_ONLY, allow("sts:*", "iam:PassRole"), allow(actions));
        everything = others + "," + allow("kms:*");
    }

    /** The template of a stack whose one resource has {@code key}. */
    abstract String template(String key);

    /** What a refusal of the first request made with the key says. */
    abstract String refusal();

    abstract void assertNotMade(String key);

    abstract void assertMadeWith(String key);

    @ParameterizedTest
    @EnumSource
    void anIdentityDeniedTheKeyIsRefusedTheResourceItsStackCreates(Identity identity) {
        String key = key();
        String role = identity == Identity.STACK_ROLE ? serviceRole("stack", others) : null;
        createAs(identity(identity, role == null ? denied("kms:*", key) : everything), template(key), role);
        assertRefused("ROLLBACK_COMPLETE", refusal());
        assertNotMade(key);
    }

    @ParameterizedTest
    @EnumSource
    void anIdentityAllowedTheKeyCreatesTheResourceWithItThroughItsStack(Identity identity) {
        String key = key();
        String role = identity == Identity.STACK_ROLE ? serviceRole("stack", everything) : null;
        createAs(identity(identity, role == null ? everything : denied("kms:*", key)), template(key), role);
        assertEquals("CREATE_COMPLETE", terminal());
        assertMadeWith(key);
    }

    void assertRefused(String status, String reason) {
        assertEquals(status, terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(reason));
    }

    /** The headers of an identity that may do what {@code statements} say; a session's policy says it. */
    Map<String, String> identity(Identity identity, String statements) {
        return switch (identity) {
            case USER, STACK_ROLE -> caller(statements);
            case FEDERATED_USER -> session(caller(everything).get("Authorization").replace("/cloudformation/", "/sts/"),
                    "GetFederationToken", "Name", "federated", "Policy", policyOf(statements));
            case ROLE_SESSION -> session(auth(account, "sts"), "AssumeRole", "RoleSessionName", "deploy", "RoleArn",
                    EnforcementFixtures.createRole(cleanup, port(), account, "/", "session-" + suffix,
                            policyOf(everything)), "Policy", policyOf(statements));
        };
    }

    private Map<String, String> session(String authorization, String action, String... parameters) {
        XmlPath issued = EnforcementFixtures.query(port(), authorization, action, parameters).statusCode(200).extract()
                .xmlPath().setRootPath(action + "Response." + action + "Result.Credentials");
        return Map.of("Authorization", auth(issued.getString("AccessKeyId"), "cloudformation"),
                "X-Amz-Security-Token", issued.getString("SessionToken"));
    }

    String everything() {
        return everything;
    }

    String denied(String action, String key) {
        return everything + "," + statement("Deny", action, key);
    }

    String key() {
        return EnforcementFixtures.createKmsKeyNamed(port(), auth(account, "kms"), "alias/stack-" + suffix);
    }
}
