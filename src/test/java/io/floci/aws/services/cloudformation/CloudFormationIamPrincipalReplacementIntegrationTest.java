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
import software.amazon.awssdk.services.iam.model.User;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A role whose {@code RoleName} or {@code Path} changes, and a user whose {@code UserName} does, is replaced: the new
 * one is made first, what the stack attaches to it moves over, and the old one goes once the update is done.
 */
@QuarkusTest
class CloudFormationIamPrincipalReplacementIntegrationTest {

    private static final String TRUST_POLICY = """
            {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                "Principal": {"Service": "ec2.amazonaws.com"}, "Action": "sts:AssumeRole"}]}""";
    private static final String TRUST = "\"AssumeRolePolicyDocument\": " + TRUST_POLICY;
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
    void aNameThatIsTakenIsRefusedAndItsRoleStays() {
        String name = stack.name() + "-one";
        String taken = stack.name() + "-taken";
        stack.create(role(name, "/", INLINE.formatted("first"), ""));
        IamClient iam = stack.client(IamClient.builder());
        String id = iam.createRole(r -> r.roleName(taken).assumeRolePolicyDocument(TRUST_POLICY)).role().roleId();

        stack.update(role(taken, "/", INLINE.formatted("first"), ""), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(id, iam.getRole(r -> r.roleName(taken)).role().roleId());
        assertEquals(List.of(), iam.listRolePolicies(r -> r.roleName(taken)).policyNames());
        assertEquals(List.of("first"), iam.listRolePolicies(r -> r.roleName(name)).policyNames());
        iam.deleteRole(r -> r.roleName(taken));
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
    void anotherNameReplacesTheUserAndRetainKeepsTheOldOne() {
        String first = stack.name() + "-one";
        String second = stack.name() + "-two";
        String third = stack.name() + "-three";
        stack.create(user(first, "", ""));
        IamClient iam = stack.client(IamClient.builder());
        User old = iam.getUser(r -> r.userName(first)).user();

        stack.update(user(second, "", CfnStackWaits.failingResourceAfter("User")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(old.userId(), iam.getUser(r -> r.userName(first)).user().userId());
        assertThrows(NoSuchEntityException.class, () -> iam.getUser(r -> r.userName(second)));

        Stack updated = stack.update(user(second, "", ""), "UPDATE_COMPLETE");
        User user = iam.getUser(r -> r.userName(second)).user();
        assertNotEquals(old.userId(), user.userId());
        assertEquals(user.arn(), CfnStackWaits.output(updated, "Arn"));
        assertEquals(List.of(READ_ONLY), iam.listAttachedUserPolicies(r -> r.userName(second)).attachedPolicies()
                .stream().map(policy -> policy.policyArn()).toList());
        assertThrows(NoSuchEntityException.class, () -> iam.getUser(r -> r.userName(first)));

        stack.update(user(third, "\"UpdateReplacePolicy\": \"Retain\", ", ""), "UPDATE_COMPLETE");
        assertEquals(user.userId(), iam.getUser(r -> r.userName(second)).user().userId());
        assertNotEquals(user.userId(), iam.getUser(r -> r.userName(third)).user().userId());
        iam.detachUserPolicy(r -> r.userName(second).policyArn(READ_ONLY));
        iam.deleteUser(r -> r.userName(second));
    }

    private static String role(String name, String path, String policies, String more) {
        return """
                {"Resources": {"Role": {"Type": "AWS::IAM::Role", "Properties": {%s, "RoleName": "%s", "Path": "%s",
                    "Policies": [%s]}}%s}}""".formatted(TRUST, name, path, policies, more);
    }

    private static String user(String name, String policy, String more) {
        return """
                {"Resources": {
                    "User": {"Type": "AWS::IAM::User", %s"Properties": {"UserName": "%s",
                        "ManagedPolicyArns": ["%s"]}}%s},
                 "Outputs": {"Arn": {"Value": {"Fn::GetAtt": ["User", "Arn"]}}}}"""
                .formatted(policy, name, READ_ONLY, more);
    }
}
