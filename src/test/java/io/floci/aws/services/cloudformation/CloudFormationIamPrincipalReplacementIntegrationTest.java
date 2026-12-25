package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.iam.model.Tag;
import software.amazon.awssdk.services.iam.model.User;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A role whose {@code RoleName} or {@code Path} changes, and a user whose {@code UserName} does, is replaced: the new
 * one is made first, what the stack attaches to it moves over, and the old one goes once the update is done.
 */
@QuarkusTest
class CloudFormationIamPrincipalReplacementIntegrationTest {

    private static final String TRUST = """
            "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                "Principal": {"Service": "ec2.amazonaws.com"}, "Action": "sts:AssumeRole"}]}""";
    private static final String INLINE = """
            {"PolicyName": "%s", "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                {"Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"}]}}""";
    private static final String READ_ONLY = "arn:aws:iam::aws:policy/ReadOnlyAccess";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-iam-replace");

    @Test
    void anotherPathReplacesTheRoleAndTakesItsAttachmentsAlong() {
        String template = """
                {"Resources": {
                    "Role": {"Type": "AWS::IAM::Role", "Properties": {%s, "Path": "/%s/"}},
                    "Policy": {"Type": "AWS::IAM::Policy", "Properties": {"PolicyName": "attached",
                        "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                            {"Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"}]},
                        "Roles": [{"Ref": "Role"}]}},
                    "Profile": {"Type": "AWS::IAM::InstanceProfile", "Properties": {"Roles": [{"Ref": "Role"}]}}},
                 "Outputs": {"Role": {"Value": {"Ref": "Role"}}, "Profile": {"Value": {"Ref": "Profile"}},
                    "Arn": {"Value": {"Fn::GetAtt": ["Role", "Arn"]}}}}
                """;
        String name = CfnStackWaits.output(stack.create(template.formatted(TRUST, "a")), "Role");
        IamClient iam = stack.client(IamClient.builder());
        Role old = iam.getRole(r -> r.roleName(name)).role();

        Stack updated = stack.update(template.formatted(TRUST, "b"), "UPDATE_COMPLETE");

        String newName = CfnStackWaits.output(updated, "Role");
        Role role = iam.getRole(r -> r.roleName(newName)).role();
        assertAll(
                () -> assertNotEquals(old.roleId(), role.roleId()),
                () -> assertEquals("/b/", role.path()),
                () -> assertEquals(role.arn(), CfnStackWaits.output(updated, "Arn")),
                () -> assertEquals(List.of("attached"), iam.listRolePolicies(r -> r.roleName(newName)).policyNames()),
                () -> assertEquals(List.of(newName), iam.getInstanceProfile(r -> r
                        .instanceProfileName(CfnStackWaits.output(updated, "Profile"))).instanceProfile().roles()
                        .stream().map(Role::roleName).toList()),
                () -> assertThrows(NoSuchEntityException.class, () -> iam.getRole(r -> r.roleName(name))));
    }

    @Test
    void aRoleWithANameNeedsAnotherOneToBeReplaced() {
        String name = stack.name() + "-role";
        stack.create(role(name, "/a/", "", ""));

        Stack failed = stack.update(role(name, "/b/", "", ""), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("CloudFormation cannot update a stack when a custom-named resource requires replacing. Rename "
                + name + " and update the stack again.", CfnStackWaits.failedResourceReason(failed.stackName()));
        assertEquals("/a/", stack.client(IamClient.builder()).getRole(r -> r.roleName(name)).role().path());
    }

    @Test
    void aFailedUpdateLeavesTheFormerRoleAsItWas() {
        String name = stack.name() + "-one";
        String other = stack.name() + "-two";
        stack.create(role(name, "/", INLINE.formatted("first") + "," + INLINE.formatted("second"), ""));
        IamClient iam = stack.client(IamClient.builder());
        String id = iam.getRole(r -> r.roleName(name)).role().roleId();

        stack.update(role(other, "/", INLINE.formatted("third"), CfnStackWaits.failingResourceAfter("Role")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(id, iam.getRole(r -> r.roleName(name)).role().roleId());
        assertEquals(List.of("first", "second"), iam.listRolePolicies(r -> r.roleName(name)).policyNames());
        assertThrows(NoSuchEntityException.class, () -> iam.getRole(r -> r.roleName(other)));

        // The stack still knows which policies are its own: the one the template drops goes.
        stack.update(role(name, "/", INLINE.formatted("first"), ""), "UPDATE_COMPLETE");
        assertEquals(List.of("first"), iam.listRolePolicies(r -> r.roleName(name)).policyNames());
    }

    @Test
    void anotherNameReplacesTheUser() {
        String name = stack.name() + "-one";
        String other = stack.name() + "-two";
        stack.create(user(name, "", ""));
        IamClient iam = stack.client(IamClient.builder());
        User old = iam.getUser(r -> r.userName(name)).user();

        stack.update(user(other, "", CfnStackWaits.failingResourceAfter("User")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(old.userId(), iam.getUser(r -> r.userName(name)).user().userId());
        assertThrows(NoSuchEntityException.class, () -> iam.getUser(r -> r.userName(other)));

        Stack updated = stack.update(user(other, "", ""), "UPDATE_COMPLETE");

        User user = iam.getUser(r -> r.userName(other)).user();
        assertAll(
                () -> assertNotEquals(old.userId(), user.userId()),
                () -> assertEquals(user.arn(), CfnStackWaits.output(updated, "Arn")),
                () -> assertEquals(List.of(READ_ONLY), iam.listAttachedUserPolicies(r -> r.userName(other))
                        .attachedPolicies().stream().map(policy -> policy.policyArn()).toList()),
                () -> assertEquals(List.of(stack.name() + "-group"), iam.listGroupsForUser(r -> r.userName(other))
                        .groups().stream().map(group -> group.groupName()).toList()),
                () -> assertTrue(iam.listUserTags(r -> r.userName(other)).tags()
                        .contains(Tag.builder().key("team").value("one").build())),
                () -> assertTrue(iam.getLoginProfile(r -> r.userName(other)).loginProfile().passwordResetRequired()),
                () -> assertThrows(NoSuchEntityException.class, () -> iam.getUser(r -> r.userName(name))));
    }

    @Test
    void aRetainedUserStaysWhenAnotherTakesItsPlace() {
        String name = stack.name() + "-one";
        String other = stack.name() + "-two";
        String retained = "\"UpdateReplacePolicy\": \"Retain\", ";
        stack.create(user(name, retained, ""));
        IamClient iam = stack.client(IamClient.builder());
        String id = iam.getUser(r -> r.userName(name)).user().userId();

        stack.update(user(other, retained, ""), "UPDATE_COMPLETE");

        assertEquals(id, iam.getUser(r -> r.userName(name)).user().userId());
        assertNotEquals(id, iam.getUser(r -> r.userName(other)).user().userId());
        iam.deleteLoginProfile(r -> r.userName(name));
        iam.detachUserPolicy(r -> r.userName(name).policyArn(READ_ONLY));
        iam.removeUserFromGroup(r -> r.userName(name).groupName(stack.name() + "-group"));
        iam.deleteUser(r -> r.userName(name));
    }

    private static String role(String name, String path, String policies, String more) {
        return """
                {"Resources": {"Role": {"Type": "AWS::IAM::Role", "Properties": {%s, "RoleName": "%s", "Path": "%s",
                    "Policies": [%s]}}%s}}""".formatted(TRUST, name, path, policies, more);
    }

    private String user(String name, String policy, String more) {
        return """
                {"Resources": {
                    "Group": {"Type": "AWS::IAM::Group", "Properties": {"GroupName": "%s-group"}},
                    "User": {"Type": "AWS::IAM::User", %s"Properties": {"UserName": "%s",
                        "Groups": [{"Ref": "Group"}], "ManagedPolicyArns": ["%s"],
                        "LoginProfile": {"Password": "Sup3r$ecret!", "PasswordResetRequired": true},
                        "Tags": [{"Key": "team", "Value": "one"}]}}%s},
                 "Outputs": {"Arn": {"Value": {"Fn::GetAtt": ["User", "Arn"]}}}}"""
                .formatted(stack.name(), policy, name, READ_ONLY, more);
    }
}
