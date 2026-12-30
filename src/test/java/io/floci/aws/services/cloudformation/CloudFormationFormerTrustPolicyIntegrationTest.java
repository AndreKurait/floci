package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.IamDocuments;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.Role;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A stack whose template has had a trust policy that is refused for a new role today, since before it was, goes on with
 * it: IAM's guide says of its controls for shared OpenID Connect providers that they "will not be evaluated by IAM for
 * existing OIDC role trust policies".
 */
@QuarkusTest
class CloudFormationFormerTrustPolicyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String PROVIDER = "token.actions.githubusercontent.com";
    private static final String SUBJECT = PROVIDER + ":sub";

    /** The trust policy, then the longest session, then what comes after the role. */
    private static final String TEMPLATE = """
            {"Resources": {
              "Role": {"Type": "AWS::IAM::Role", "Properties": {
                "AssumeRolePolicyDocument": %s, "MaxSessionDuration": %d}}%s
            }}""";
    private static final String OPEN = trust("");
    private static final String SCOPED = trust(",\"Condition\":{\"StringLike\":{\"" + SUBJECT
            + "\":\"repo:acme/*\"}}");

    @Inject
    CloudFormationService cloudFormation;

    @Inject
    IamService iamService;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("former-trust", ACCOUNT);

    @Test
    void anUpdateOfAnotherSettingLeavesItAsItIs() {
        String role = roleOfAnEarlierVersion();

        stack.update(TEMPLATE.formatted(OPEN, 7200, ""), "UPDATE_COMPLETE");

        assertOpen(role, 7200);
    }

    @Test
    void theUpdateAfterAFailedOneLeavesItAsItIs() {
        String role = roleOfAnEarlierVersion();
        stack.updateWithoutRollback(TEMPLATE.formatted(OPEN, 7200, CfnStackWaits.failingResourceAfter("Role")),
                "UPDATE_FAILED");
        assertOpen(role, 7200);

        stack.updateWithoutRollback(TEMPLATE.formatted(OPEN, 10800, ""), "UPDATE_COMPLETE");

        assertOpen(role, 10800);
    }

    @Test
    void aFailedUpdateGoesBackToIt() {
        String role = roleOfAnEarlierVersion();

        stack.update(TEMPLATE.formatted(SCOPED, 7200, CfnStackWaits.failingResourceAfter("Role")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertOpen(role, 3600);
    }

    @Test
    void rollbackStackGoesBackToIt() {
        String role = roleOfAnEarlierVersion();
        stack.updateWithoutRollback(TEMPLATE.formatted(SCOPED, 7200, CfnStackWaits.failingResourceAfter("Role")),
                "UPDATE_FAILED");
        assertTrue(trustOf(role(role)).contains(SUBJECT));

        stack.rollBack();

        assertOpen(role, 3600);
    }

    @Test
    void anUpdateToAnotherOneOfTheKindIsRefused() {
        String role = roleOfAnEarlierVersion();

        stack.update(TEMPLATE.formatted(OPEN.replace(PROVIDER, "gitlab.com"), 7200, ""), "UPDATE_ROLLBACK_COMPLETE");

        String reason = stack.reasonOf(stack.name(), "Role");
        assertTrue(reason.contains("must evaluate"), reason);
        assertOpen(role, 3600);
    }

    /** The name of the role of a stack that an earlier version deployed with the open trust policy. */
    private String roleOfAnEarlierVersion() {
        stack.create(TEMPLATE.formatted(SCOPED, 3600, ""));
        String role = stack.resources(stack.name()).get("Role");
        cloudFormation.describeStacks(stack.name(), Region.US_EAST_1.id()).getFirst()
                .setTemplateBody(TEMPLATE.formatted(OPEN, 3600, ""));
        RequestScopes.runAs(ACCOUNT, () -> iamService.restoreAssumeRolePolicy(role, OPEN));
        assertOpen(role, 3600);
        return role;
    }

    private void assertOpen(String name, int longestSession) {
        Role role = role(name);
        assertEquals(longestSession, role.maxSessionDuration());
        String trust = trustOf(role);
        assertTrue(trust.contains(PROVIDER), trust);
        assertFalse(trust.contains(SUBJECT), trust);
    }

    private Role role(String name) {
        return stack.client(IamClient.builder()).getRole(request -> request.roleName(name)).role();
    }

    private static String trustOf(Role role) {
        return IamDocuments.decoded(role.assumeRolePolicyDocument());
    }

    private static String trust(String condition) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Federated\":"
                + "\"arn:aws:iam::" + ACCOUNT + ":oidc-provider/" + PROVIDER + "\"},"
                + "\"Action\":\"sts:AssumeRoleWithWebIdentity\"" + condition + "}]}";
    }
}
