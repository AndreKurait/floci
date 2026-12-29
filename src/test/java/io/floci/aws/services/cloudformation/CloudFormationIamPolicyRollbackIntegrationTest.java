package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Capability;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.Group;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An update that changes an {@code AWS::IAM::Policy} and then fails on a later resource leaves every
 * role, user and group with the inline policies it had before.
 */
@QuarkusTest
class CloudFormationIamPolicyRollbackIntegrationTest {

    private static final String BASE = policy("app", "s3:GetObject", "RoleA", "UserA", "GroupA");

    private static final String TEMPLATE = """
            {"Resources": {
              "RA": {"Type": "AWS::IAM::Role", "Properties": {"RoleName": "%1$s-ra",
                "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "sts:AssumeRole"}]}
              }},
              "RB": {"Type": "AWS::IAM::Role", "Properties": {"RoleName": "%1$s-rb",
                "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "sts:AssumeRole"}]}
              }},
              "U": {"Type": "AWS::IAM::User", "Properties": {"UserName": "%1$s-u"}},
              "U2": {"Type": "AWS::IAM::User", "Properties": {"UserName": "%1$s-u2"}},
              "P": {"Type": "AWS::IAM::Policy", "Properties": {
                "PolicyName": "%2$s",
                "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Action": "%3$s", "Resource": "*"}]},
                "Roles": %4$s, "Users": %5$s
              }}%6$s
            }}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-policy-rollback");

    @ParameterizedTest(name = "{0}")
    @MethodSource("changes")
    void failedUpdateRestoresTheInlinePolicies(String change, String changed, String action, Set<String> policies) {
        Stack created = create();
        Map<String, String> original = inlinePolicies(created);
        assertEquals(3, original.size(), original.toString());

        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        String failing = template(changed, CfnStackWaits.failingResourceAfter("Policy"));
        cloudFormation.updateStack(r -> r.stackName(stack.name()).templateBody(failing)
                .capabilities(Capability.CAPABILITY_NAMED_IAM));
        String status = CfnStackWaits.awaitTerminal(stack.name()).status();

        assertEquals(original, inlinePolicies(created));
        assertEquals("UPDATE_ROLLBACK_COMPLETE", status);
        assertEquals("app", cloudFormation.describeStackResource(r -> r.stackName(stack.name())
                .logicalResourceId("Policy")).stackResourceDetail().physicalResourceId());

        Stack updated = stack.update(template(changed, ""), "UPDATE_COMPLETE");
        Map<String, String> applied = inlinePolicies(updated);
        assertEquals(policies, applied.keySet());
        applied.forEach((name, document) -> assertTrue(document.contains(action), name + ": " + document));
    }

    private static Stream<Arguments> changes() {
        return Stream.of(
                Arguments.of("document changed", policy("app", "s3:*", "RoleA", "UserA", "GroupA"),
                        "s3:*", Set.of("RoleA/app", "UserA/app", "GroupA/app")),
                Arguments.of("principals added", policy("app", "s3:GetObject",
                        "RoleA\"}, {\"Ref\": \"RoleB", "UserA\"}, {\"Ref\": \"UserB",
                        "GroupA\"}, {\"Fn::Sub\": \"${AWS::StackName}-GroupB"),
                        "s3:GetObject", Set.of("RoleA/app", "RoleB/app", "UserA/app", "UserB/app",
                                "GroupA/app", "GroupB/app")),
                Arguments.of("principals swapped", policy("app", "s3:*", "RoleB", "UserB", "GroupB"),
                        "s3:*", Set.of("RoleB/app", "UserB/app", "GroupB/app")),
                Arguments.of("policy renamed", policy("renamed", "s3:*", "RoleA", "UserA", "GroupA"),
                        "s3:*", Set.of("RoleA/renamed", "UserA/renamed", "GroupA/renamed")),
                Arguments.of("policy renamed and principals swapped",
                        policy("renamed", "s3:*", "RoleB", "UserB", "GroupB"),
                        "s3:*", Set.of("RoleB/renamed", "UserB/renamed", "GroupB/renamed")));
    }

    /** What the stack recorded as its own is rolled back too, or the next update would remove the wrong policies. */
    @Test
    void updateAfterTheRollbackRemovesThePolicyFromTheOriginalPrincipals() {
        create();
        stack.update(template(policy("renamed", "s3:*", "RoleB", "UserB", "GroupB"),
                CfnStackWaits.failingResourceAfter("Policy")), "UPDATE_ROLLBACK_COMPLETE");

        Stack updated = stack.update(template("""
                "PolicyName": "app", "Roles": [{"Ref": "RoleB"}], "PolicyDocument": %s"""
                .formatted(document("s3:*")), ""), "UPDATE_COMPLETE");

        Map<String, String> policies = inlinePolicies(updated);
        assertEquals(1, policies.size(), policies.toString());
        assertEquals("RoleB/app", policies.keySet().iterator().next());
    }

    @Test
    void failedUpdateGivesEveryPrincipalItsOldPolicyBackAndTakesOffWhatTheUpdateAdded() {
        String policy = stack.name() + "-pol";
        stack.create(TEMPLATE.formatted(stack.name(), policy, "s3:GetObject",
                "[{\"Ref\": \"RA\"}]", "[{\"Ref\": \"U\"}]", ""));
        IamClient iam = stack.client(IamClient.builder());
        assertTrue(decoded(iam.getRolePolicy(request -> request.roleName(stack.name() + "-ra").policyName(policy))
                .policyDocument()).contains("s3:GetObject"));

        stack.update(TEMPLATE.formatted(stack.name(), policy, "s3:PutObject",
                "[{\"Ref\": \"RB\"}]", "[{\"Ref\": \"U2\"}]", CfnStackWaits.failingResourceAfter("P")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a failed update of an inline policy that rolled back with the role and user no longer
        // holding the policy, or with the new role and user holding the document the update wrote.
        assertPolicyRestored(policy);
        assertEquals(List.of(policy), iam.listRolePolicies(request -> request.roleName(stack.name() + "-ra"))
                .policyNames());
        String role = decoded(iam.getRolePolicy(request -> request.roleName(stack.name() + "-ra")
                .policyName(policy)).policyDocument());
        assertTrue(role.contains("s3:GetObject") && !role.contains("s3:PutObject"), role);
        String user = decoded(iam.getUserPolicy(request -> request.userName(stack.name() + "-u")
                .policyName(policy)).policyDocument());
        assertTrue(user.contains("s3:GetObject") && !user.contains("s3:PutObject"), user);
        assertEquals(List.of(), iam.listRolePolicies(request -> request.roleName(stack.name() + "-rb"))
                .policyNames());
        assertEquals(List.of(), iam.listUserPolicies(request -> request.userName(stack.name() + "-u2"))
                .policyNames());
    }

    @Test
    void failedRenameLeavesTheRolesHoldingTheOldNameOnly() {
        String before = stack.name() + "-one";
        String after = stack.name() + "-two";
        stack.create(TEMPLATE.formatted(stack.name(), before, "s3:GetObject",
                "[{\"Ref\": \"RA\"}, {\"Ref\": \"RB\"}]", "[]", ""));
        IamClient iam = stack.client(IamClient.builder());

        stack.update(TEMPLATE.formatted(stack.name(), after, "s3:GetObject",
                "[{\"Ref\": \"RA\"}]", "[]", CfnStackWaits.failingResourceAfter("P")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a rollback that left the new name on the role that kept the policy, or never put the old
        // name back on the role the update took it off.
        StackResourceDetail resource = assertPolicyRestored(before);
        assertEquals(before, resource.physicalResourceId());
        assertEquals(List.of(before), iam.listRolePolicies(request -> request.roleName(stack.name() + "-ra"))
                .policyNames());
        assertEquals(List.of(before), iam.listRolePolicies(request -> request.roleName(stack.name() + "-rb"))
                .policyNames());
        assertFalse(iam.listRolePolicies(request -> request.roleName(stack.name() + "-ra")).policyNames()
                .contains(after));
    }

    private StackResourceDetail assertPolicyRestored(String policyName) {
        StackResourceDetail resource = stack.client(CloudFormationClient.builder()).describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId("P")).stackResourceDetail();
        // The status the policy had before the update: the provisioner undid the update itself.
        assertEquals("CREATE_COMPLETE", resource.resourceStatusAsString(), resource.resourceStatusReason());
        assertEquals(policyName, resource.physicalResourceId());
        return resource;
    }

    private static String decoded(String encoded) {
        return URLDecoder.decode(encoded, StandardCharsets.UTF_8);
    }

    @AfterEach
    void deleteGroups() {
        // Runs before the extension deletes the stack, whose policy delete accepts a group that is gone.
        IamClient iam = stack.client(IamClient.builder());
        List<String> owned = List.of(groupName("GroupA"), groupName("GroupB"));
        for (String group : iam.listGroups().groups().stream().map(Group::groupName).filter(owned::contains)
                .toList()) {
            iam.listGroupPolicies(r -> r.groupName(group)).policyNames()
                    .forEach(name -> iam.deleteGroupPolicy(r -> r.groupName(group).policyName(name)));
            iam.deleteGroup(r -> r.groupName(group));
        }
    }

    /** Creates the stack. The groups come from IAM, so that the policy is on principals the stack does not own too. */
    private Stack create() {
        IamClient iam = stack.client(IamClient.builder());
        iam.createGroup(r -> r.groupName(groupName("GroupA")));
        iam.createGroup(r -> r.groupName(groupName("GroupB")));
        return stack.create(template(BASE, ""));
    }

    private String groupName(String group) {
        return stack.name() + "-" + group;
    }

    /** Every inline policy document on the stack's principals, by principal output and policy name. */
    private Map<String, String> inlinePolicies(Stack current) {
        IamClient iam = stack.client(IamClient.builder());
        Map<String, String> policies = new TreeMap<>();
        for (String output : List.of("RoleA", "RoleB")) {
            String role = CfnStackWaits.output(current, output);
            iam.listRolePolicies(r -> r.roleName(role)).policyNames().forEach(name -> policies.put(
                    output + "/" + name,
                    decoded(iam.getRolePolicy(r -> r.roleName(role).policyName(name)).policyDocument())));
        }
        for (String output : List.of("UserA", "UserB")) {
            String user = CfnStackWaits.output(current, output);
            iam.listUserPolicies(r -> r.userName(user)).policyNames().forEach(name -> policies.put(
                    output + "/" + name,
                    decoded(iam.getUserPolicy(r -> r.userName(user).policyName(name)).policyDocument())));
        }
        for (String output : List.of("GroupA", "GroupB")) {
            String group = groupName(output);
            iam.listGroupPolicies(r -> r.groupName(group)).policyNames().forEach(name -> policies.put(
                    output + "/" + name,
                    decoded(iam.getGroupPolicy(r -> r.groupName(group).policyName(name)).policyDocument())));
        }
        return policies;
    }

    private static String policy(String name, String action, String role, String user, String group) {
        return """
                "PolicyName": "%s", "PolicyDocument": %s,
                "Roles": [{"Ref": "%s"}], "Users": [{"Ref": "%s"}], "Groups": [{"Fn::Sub": "${AWS::StackName}-%s"}]"""
                .formatted(name, document(action), role, user, group);
    }

    private static String document(String action) {
        return """
                {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Action": "%s", "Resource": "*"}]}""".formatted(action);
    }

    private static String template(String policyProperties, String laterResource) {
        String role = """
                {"Type": "AWS::IAM::Role", "Properties": {"AssumeRolePolicyDocument": {"Version": "2012-10-17",
                  "Statement": [{"Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"},
                  "Action": "sts:AssumeRole"}]}}}""";
        return """
                {"Resources": {
                  "RoleA": %1$s, "RoleB": %1$s,
                  "UserA": {"Type": "AWS::IAM::User"}, "UserB": {"Type": "AWS::IAM::User"},
                  "Policy": {"Type": "AWS::IAM::Policy", "Properties": {%2$s}}%3$s
                },
                "Outputs": {
                  "RoleA": {"Value": {"Ref": "RoleA"}}, "RoleB": {"Value": {"Ref": "RoleB"}},
                  "UserA": {"Value": {"Ref": "UserA"}}, "UserB": {"Value": {"Ref": "UserB"}}
                }}""".formatted(role, policyProperties, laterResource);
    }
}
