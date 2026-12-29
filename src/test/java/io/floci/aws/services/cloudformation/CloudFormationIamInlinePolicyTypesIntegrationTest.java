package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamDocuments;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code AWS::IAM::RolePolicy}, {@code UserPolicy} and {@code GroupPolicy} put an inline policy on a principal the
 * stack need not own, as far as the caller of the stack operation may do so through IAM.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationIamInlinePolicyTypesIntegrationTest extends CloudFormationEnforcementFixture {

    private final String principal = "app-" + suffix;

    @BeforeEach
    void principals() {
        EnforcementFixtures.createRole(cleanup, port(), account, "/", principal, TRUST_EC2, NOTHING);
        EnforcementFixtures.createUser(cleanup, port(), root.get("Authorization").replace("/cloudformation/", "/iam/"),
                principal);
        iam("CreateGroup", "GroupName", principal).statusCode(200);
        cleanup.register(() -> iam("DeleteGroup", "GroupName", principal));
        cleanup.register(() -> iam("DeleteGroupPolicy", "GroupName", principal, "PolicyName", "one"));
    }

    /** The caller may put and take off this policy type on this principal, and nothing else in IAM. */
    @ParameterizedTest
    @ValueSource(strings = {"Role", "User", "Group"})
    void theDocumentedPermissionsPutChangeRenameAndDeleteThePolicy(String kind) {
        Map<String, String> caller = caller(STACKS_ONLY, "{\"Effect\":\"Allow\",\"Action\":[\"iam:Put" + kind
                + "Policy\",\"iam:Delete" + kind + "Policy\"],\"Resource\":\"" + arn(kind) + "\"}");

        deploy("CreateStack", caller, template(kind, "one", "sns:Publish"), "CREATE_COMPLETE");
        assertHolds(kind, "one", "sns:Publish");
        deploy("UpdateStack", caller, template(kind, "one", "sqs:SendMessage"), "UPDATE_COMPLETE");
        assertHolds(kind, "one", "sqs:SendMessage");
        deploy("UpdateStack", caller, template(kind, "two", "sqs:SendMessage"), "UPDATE_COMPLETE");
        assertHolds(kind, "two", "sqs:SendMessage");
        assertHoldsNone(kind, "one");

        deleteStack(caller);
        assertHoldsNone(kind, "two");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "User", "Group"})
    void aCallerWithoutTheRightPutsNoPolicy(String kind) {
        assertCreateRefused(caller(STACKS_ONLY), template(kind, "one", "*"), "iam:Put" + kind + "Policy", arn(kind));

        assertHoldsNone(kind, "one");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "User", "Group"})
    void aRefusedChangeKeepsTheEarlierPolicy(String kind) {
        deploy("CreateStack", root, template(kind, "one", "sns:Publish"), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY), template(kind, "one", "*"), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("iam:Put" + kind + "Policy"));
        assertHolds(kind, "one", "sns:Publish");
    }

    /** A later resource fails, so what the update did to the policy is undone, in place or as a replacement. */
    @ParameterizedTest
    @ValueSource(strings = {"Role", "User", "Group"})
    void aFailedUpdatePutsTheEarlierPolicyBack(String kind) {
        deploy("CreateStack", root, template(kind, "one", "sns:Publish"), "CREATE_COMPLETE");

        for (String name : new String[] {"one", "two"}) {
            String failing = template(kind, name, "*")
                    .replaceFirst("}}$", CfnStackWaits.failingResourceAfter("Resource") + "}}");
            deploy("UpdateStack", root, failing, "UPDATE_ROLLBACK_COMPLETE");
            assertHolds(kind, "one", "sns:Publish");
        }
        assertHoldsNone(kind, "two");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Role", "User", "Group"})
    void aPolicyThePrincipalHasIsNotOverwrittenOrDeleted(String kind) {
        iam("Put" + kind + "Policy", kind + "Name", principal, "PolicyName", "one", "PolicyDocument",
                policyOf(statement("Deny", "sns:Publish", "*"))).statusCode(200);

        deploy("CreateStack", root, template(kind, "one", "*"), "ROLLBACK_COMPLETE");

        assertEquals("Resource of type 'AWS::IAM::" + kind + "Policy' with identifier 'one|" + principal
                + "' already exists.", CfnStackWaits.failedResourceReason(stack, root.get("Authorization")));
        assertHolds(kind, "one", "sns:Publish");
    }

    private String arn(String kind) {
        return "arn:aws:iam::" + account + ":" + kind.toLowerCase() + "/" + principal;
    }

    private String template(String kind, String name, String action) {
        return resource("AWS::IAM::" + kind + "Policy", "\"PolicyName\":\"" + name + "\",\"" + kind + "Name\":\""
                + principal + "\",\"PolicyDocument\":" + policyOf(statement("Allow", action, "*")));
    }

    private void assertHolds(String kind, String name, String action) {
        assertThat(iam("Get" + kind + "Policy", kind + "Name", principal, "PolicyName", name).statusCode(200)
                .extract().asString(), IamDocuments.decoded(containsString(action)));
    }

    private void assertHoldsNone(String kind, String name) {
        iam("Get" + kind + "Policy", kind + "Name", principal, "PolicyName", name).statusCode(404);
    }
}
