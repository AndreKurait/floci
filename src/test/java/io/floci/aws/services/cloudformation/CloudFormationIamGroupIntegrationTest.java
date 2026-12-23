package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * A stack makes an {@code AWS::IAM::Group}, its {@code GroupPolicy} and its members, whose requests the group's
 * policies then decide, as far as the caller of the stack operation may do so through IAM.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationIamGroupIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String PUBLISH = statement("Allow", "sns:Publish", "*");
    private static final String SEND = statement("Allow", "sqs:SendMessage", "*");

    private final String group = "team-" + suffix;
    private final String member = "member-" + suffix;

    @Test
    void theDocumentedPermissionsMakeChangeAndDeleteAGroupWithItsMembers() {
        user(member, statement("Allow", "iam:ListUsers", "*"));
        Map<String, String> caller = caller(STACKS_ONLY, allow("iam:CreateGroup", "iam:UpdateGroup", "iam:DeleteGroup",
                "iam:AttachGroupPolicy", "iam:DetachGroupPolicy", "iam:PutGroupPolicy", "iam:DeleteGroupPolicy",
                "iam:AddUserToGroup", "iam:RemoveUserFromGroup"));

        deploy("CreateStack", caller, template("/first/", "ReadOnlyAccess", PUBLISH, true), "CREATE_COMPLETE");
        assertThat(get("ListGroupsForUser", "UserName", member), containsString("group/first/" + group));
        assertThat(get("ListAttachedGroupPolicies"), containsString("ReadOnlyAccess"));
        assertThat(get("GetGroupPolicy", "GroupName", group, "PolicyName", "own"), containsString("Publish"));
        assertThat(get("GetGroupPolicy", "GroupName", group, "PolicyName", "more"), containsString("Publish"));

        deploy("UpdateStack", caller, template("/second/", "SecurityAudit", SEND, false),
                "UPDATE_COMPLETE");
        assertThat(get("ListGroupsForUser", "UserName", member), not(containsString(group)));
        assertThat(get("ListAttachedGroupPolicies"), not(containsString("ReadOnlyAccess")));
        assertThat(get("GetGroupPolicy", "GroupName", group, "PolicyName", "more"), containsString("SendMessage"));

        deleteStack(caller);
        iam("GetGroup", "GroupName", group).statusCode(404);
    }

    /** What the type was a stub for: a Deny in the group's policy had no effect on its members. */
    @Test
    void aDenyInTheGroupsPolicyHoldsForItsMembers() {
        Map<String, String> credentials = user(member, statement("Allow", "cloudformation:*", "*"));
        cfn("DescribeStacks", credentials).when().post("/").then().statusCode(400);

        deploy("CreateStack", root, template("/", "ReadOnlyAccess",
                statement("Deny", "cloudformation:*", "*"), true), "CREATE_COMPLETE");

        cfn("DescribeStacks", credentials).when().post("/").then().statusCode(403);
        deleteStack(root);
        cfn("DescribeStacks", credentials).when().post("/").then().statusCode(400);
    }

    @Test
    void aCallerWithoutTheRightsMakesNoGroupAndAddsNoMember() {
        user(member, STACKS_ONLY);
        iam("CreateGroup", "GroupName", "admins-" + suffix).statusCode(200);
        cleanup.register(() -> iam("DeleteGroup", "GroupName", "admins-" + suffix));

        assertCreateRefused(caller(STACKS_ONLY), resource("AWS::IAM::Group", "\"GroupName\":\"" + group + "\""),
                "iam:CreateGroup", ":group/" + group);
        iam("GetGroup", "GroupName", group).statusCode(404);
        deleteStack(root);

        assertCreateRefused(caller(STACKS_ONLY), resource("AWS::IAM::UserToGroupAddition", "\"GroupName\":\"admins-"
                + suffix + "\",\"Users\":[\"" + member + "\"]"), "iam:AddUserToGroup", ":group/admins-" + suffix);
        assertThat(get("ListGroupsForUser", "UserName", member), not(containsString("admins-")));
    }

    /** A later resource fails, so the group, its policies and its members are as they were. */
    @Test
    void aFailedUpdatePutsTheGroupBack() {
        user(member, STACKS_ONLY);
        deploy("CreateStack", root, template("/first/", "ReadOnlyAccess", PUBLISH, true), "CREATE_COMPLETE");

        String failing = template("/second/", "SecurityAudit", SEND, false)
                .replaceFirst("}}$", CfnStackWaits.failingResourceAfter("More") + "}}");
        deploy("UpdateStack", root, failing, "UPDATE_ROLLBACK_COMPLETE");

        assertThat(get("ListGroupsForUser", "UserName", member), containsString("group/first/" + group));
        assertThat(get("ListAttachedGroupPolicies"), containsString("ReadOnlyAccess"));
        assertThat(get("ListAttachedGroupPolicies"), not(containsString("SecurityAudit")));
        assertThat(get("GetGroupPolicy", "GroupName", group, "PolicyName", "own"), containsString("Publish"));
        assertThat(get("GetGroupPolicy", "GroupName", group, "PolicyName", "more"), containsString("Publish"));
    }

    private String get(String action, String... parameters) {
        String[] named = parameters.length == 0 ? new String[] {"GroupName", group} : parameters;
        return iam(action, named).statusCode(200).extract().asString();
    }

    private String template(String path, String managedPolicy, String statement, boolean withMember) {
        String document = policyOf(statement);
        return ("{\"Resources\":{\"Group\":{\"Type\":\"AWS::IAM::Group\",\"Properties\":{\"GroupName\":\"%s\","
                + "\"Path\":\"%s\",\"ManagedPolicyArns\":[\"arn:aws:iam::aws:policy/%s\"],"
                + "\"Policies\":[{\"PolicyName\":\"own\",\"PolicyDocument\":%s}]}},"
                + "\"Members\":{\"Type\":\"AWS::IAM::UserToGroupAddition\",\"Properties\":{\"GroupName\":"
                + "{\"Ref\":\"Group\"},\"Users\":[%s]}},"
                + "\"More\":{\"Type\":\"AWS::IAM::GroupPolicy\",\"DependsOn\":\"Members\",\"Properties\":{"
                + "\"PolicyName\":\"more\",\"GroupName\":{\"Ref\":\"Group\"},\"PolicyDocument\":%s}}}}")
                .formatted(group, path, managedPolicy, document, withMember ? "\"" + member + "\"" : "", document);
    }
}
