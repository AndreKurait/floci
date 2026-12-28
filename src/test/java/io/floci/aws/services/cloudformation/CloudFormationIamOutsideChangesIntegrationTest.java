package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AttachedPermissionsBoundary;
import software.amazon.awssdk.services.iam.model.AttachedPolicy;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.iam.model.User;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * An update writes what the template changed of a role, a user or a group, and leaves the rest as it was changed
 * outside.
 */
@QuarkusTest
class CloudFormationIamOutsideChangesIntegrationTest {

    private static final String READ_ONLY = "arn:aws:iam::aws:policy/ReadOnlyAccess";
    private static final String POWER_USER = "arn:aws:iam::aws:policy/PowerUserAccess";
    private static final String VIEW_ONLY = "arn:aws:iam::aws:policy/job-function/ViewOnlyAccess";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-iam-outside");

    @Test
    void aRoleKeepsWhatTheTemplateDidNotChange() {
        ObjectNode properties = JacksonConfig.jsonMapper().createObjectNode().put("PermissionsBoundary", READ_ONLY)
                .put("Description", "template").put("MaxSessionDuration", 7200).put("MaxSigninSessionDuration", 7200);
        properties.set("AssumeRolePolicyDocument", JacksonConfig.jsonMapper().readTree(trustOf("lambda")));
        String name = create("AWS::IAM::Role", properties);
        iam().putRolePermissionsBoundary(r -> r.roleName(name).permissionsBoundary(POWER_USER));
        iam().updateRole(r -> r.roleName(name).description("outside").maxSessionDuration(10800)
                .maxSigninSessionDuration(14400));
        iam().updateAssumeRolePolicy(r -> r.roleName(name).policyDocument(trustOf("ec2")));

        ObjectNode tagged = properties.deepCopy();
        tagged.set("Tags", tags());
        update("AWS::IAM::Role", tagged);

        assertEquals(POWER_USER, arn(role(name).permissionsBoundary()));
        assertChangedOutside(role(name));

        update("AWS::IAM::Role", properties.put("PermissionsBoundary", VIEW_ONLY));

        assertEquals(VIEW_ONLY, arn(role(name).permissionsBoundary()));
        assertChangedOutside(role(name));

        properties.remove("PermissionsBoundary");
        update("AWS::IAM::Role", properties);

        assertNull(role(name).permissionsBoundary());
        assertChangedOutside(role(name));
    }

    @Test
    void aUserKeepsWhatTheTemplateDidNotChange() {
        ObjectNode properties = JacksonConfig.jsonMapper().createObjectNode().put("PermissionsBoundary", READ_ONLY)
                .put("Path", "/template/");
        String name = create("AWS::IAM::User", properties);
        iam().putUserPermissionsBoundary(r -> r.userName(name).permissionsBoundary(POWER_USER));
        iam().updateUser(r -> r.userName(name).newPath("/outside/"));

        ObjectNode tagged = properties.deepCopy();
        tagged.set("Tags", tags());
        update("AWS::IAM::User", tagged);

        assertEquals(POWER_USER, arn(user(name).permissionsBoundary()));
        assertEquals("/outside/", user(name).path());

        update("AWS::IAM::User", properties.put("PermissionsBoundary", VIEW_ONLY));

        assertEquals(VIEW_ONLY, arn(user(name).permissionsBoundary()));
        assertEquals("/outside/", user(name).path());

        update("AWS::IAM::User", properties.put("Path", "/changed/"));

        assertEquals("/changed/", user(name).path());
    }

    @Test
    void aRoleStaysWithoutThePoliciesTakenOffIt() {
        ObjectNode properties = policies();
        properties.set("AssumeRolePolicyDocument", JacksonConfig.jsonMapper().readTree(trustOf("lambda")));
        String name = create("AWS::IAM::Role", properties);
        iam().detachRolePolicy(r -> r.roleName(name).policyArn(POWER_USER));
        iam().deleteRolePolicy(r -> r.roleName(name).policyName("taken"));
        iam().putRolePolicy(r -> r.roleName(name).policyName("edited").policyDocument(allow("s3:ListAllMyBuckets")));

        update("AWS::IAM::Role", properties.put("Description", "changed"));

        assertEquals("changed", role(name).description());
        assertEquals(Set.of(READ_ONLY), attached(iam().listAttachedRolePolicies(r -> r.roleName(name))
                .attachedPolicies()));
        assertEquals(List.of("edited"), iam().listRolePolicies(r -> r.roleName(name)).policyNames());
        assertThat(decoded(iam().getRolePolicy(r -> r.roleName(name).policyName("edited")).policyDocument()),
                containsString("s3:ListAllMyBuckets"));

        properties.putArray("ManagedPolicyArns").add(VIEW_ONLY);
        properties.putArray("Policies");
        update("AWS::IAM::Role", properties);

        assertEquals(Set.of(VIEW_ONLY), attached(iam().listAttachedRolePolicies(r -> r.roleName(name))
                .attachedPolicies()));
        assertEquals(List.of(), iam().listRolePolicies(r -> r.roleName(name)).policyNames());
    }

    @Test
    void aUserStaysWithoutThePoliciesAndGroupsTakenOffIt() {
        ObjectNode properties = policies();
        properties.putArray("Groups").addObject().put("Ref", "Team");
        String name = create("AWS::IAM::User", properties);
        iam().removeUserFromGroup(r -> r.groupName(stack.resources(stack.name()).get("Team")).userName(name));
        iam().detachUserPolicy(r -> r.userName(name).policyArn(POWER_USER));
        iam().deleteUserPolicy(r -> r.userName(name).policyName("taken"));
        iam().putUserPolicy(r -> r.userName(name).policyName("edited").policyDocument(allow("s3:ListAllMyBuckets")));

        update("AWS::IAM::User", properties.put("Path", "/changed/"));

        assertEquals("/changed/", user(name).path());
        assertEquals(List.of(), iam().listGroupsForUser(r -> r.userName(name)).groups());
        assertEquals(Set.of(READ_ONLY), attached(iam().listAttachedUserPolicies(r -> r.userName(name))
                .attachedPolicies()));
        assertEquals(List.of("edited"), iam().listUserPolicies(r -> r.userName(name)).policyNames());
        assertThat(decoded(iam().getUserPolicy(r -> r.userName(name).policyName("edited")).policyDocument()),
                containsString("s3:ListAllMyBuckets"));

        properties.putArray("ManagedPolicyArns").add(VIEW_ONLY);
        properties.putArray("Policies");
        update("AWS::IAM::User", properties);

        assertEquals(Set.of(VIEW_ONLY), attached(iam().listAttachedUserPolicies(r -> r.userName(name))
                .attachedPolicies()));
        assertEquals(List.of(), iam().listUserPolicies(r -> r.userName(name)).policyNames());
    }

    @Test
    void aGroupStaysWithoutThePoliciesTakenOffIt() {
        ObjectNode properties = policies().put("Path", "/template/");
        String name = create("AWS::IAM::Group", properties);
        iam().detachGroupPolicy(r -> r.groupName(name).policyArn(POWER_USER));
        iam().deleteGroupPolicy(r -> r.groupName(name).policyName("taken"));
        iam().putGroupPolicy(r -> r.groupName(name).policyName("edited").policyDocument(allow("s3:ListAllMyBuckets")));

        update("AWS::IAM::Group", properties.put("Path", "/changed/"));

        assertEquals("/changed/", iam().getGroup(r -> r.groupName(name)).group().path());
        assertEquals(Set.of(READ_ONLY), attached(iam().listAttachedGroupPolicies(r -> r.groupName(name))
                .attachedPolicies()));
        assertEquals(List.of("edited"), iam().listGroupPolicies(r -> r.groupName(name)).policyNames());
        assertThat(decoded(iam().getGroupPolicy(r -> r.groupName(name).policyName("edited")).policyDocument()),
                containsString("s3:ListAllMyBuckets"));

        iam().updateGroup(r -> r.groupName(name).newPath("/outside/"));
        properties.putArray("ManagedPolicyArns").add(VIEW_ONLY);
        properties.putArray("Policies");
        update("AWS::IAM::Group", properties);

        assertEquals("/outside/", iam().getGroup(r -> r.groupName(name)).group().path());
        assertEquals(Set.of(VIEW_ONLY), attached(iam().listAttachedGroupPolicies(r -> r.groupName(name))
                .attachedPolicies()));
        assertEquals(List.of(), iam().listGroupPolicies(r -> r.groupName(name)).policyNames());
    }

    /** Two managed policies and two inline ones, {@code edited} and {@code taken}. */
    private static ObjectNode policies() {
        ObjectNode properties = JacksonConfig.jsonMapper().createObjectNode();
        properties.putArray("ManagedPolicyArns").add(READ_ONLY).add(POWER_USER);
        for (String name : List.of("edited", "taken")) {
            properties.withArray("Policies").addObject().put("PolicyName", name)
                    .set("PolicyDocument", JacksonConfig.jsonMapper().readTree(allow("s3:GetObject")));
        }
        return properties;
    }

    private static String allow(String action) {
        return """
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "%s", "Resource": "*"}]}"""
                .formatted(action);
    }

    private static Set<String> attached(List<AttachedPolicy> policies) {
        return policies.stream().map(AttachedPolicy::policyArn).collect(Collectors.toSet());
    }

    private static String decoded(String document) {
        return URLDecoder.decode(document, StandardCharsets.UTF_8);
    }

    private static void assertChangedOutside(Role role) {
        assertEquals("outside", role.description());
        assertEquals(10800, role.maxSessionDuration());
        assertEquals(14400, role.maxSigninSessionDuration());
        assertThat(decoded(role.assumeRolePolicyDocument()), containsString("ec2.amazonaws.com"));
    }

    private static String arn(AttachedPermissionsBoundary boundary) {
        return boundary.permissionsBoundaryArn();
    }

    private String create(String type, ObjectNode properties) {
        return CfnStackWaits.output(stack.create(template(type, properties)), "Name");
    }

    private void update(String type, ObjectNode properties) {
        stack.update(template(type, properties), "UPDATE_COMPLETE");
    }

    private Role role(String name) {
        return iam().getRole(r -> r.roleName(name)).role();
    }

    private User user(String name) {
        return iam().getUser(r -> r.userName(name)).user();
    }

    private IamClient iam() {
        return stack.client(IamClient.builder());
    }

    private static String trustOf(String service) {
        return """
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "sts:AssumeRole",
                  "Principal": {"Service": "%s.amazonaws.com"}}]}""".formatted(service);
    }

    private static JsonNode tags() {
        return JacksonConfig.jsonMapper().readTree("[{\"Key\": \"team\", \"Value\": \"a\"}]");
    }

    private static String template(String type, ObjectNode properties) {
        return """
                {"Resources": {"Team": {"Type": "AWS::IAM::Group"}, "Principal": {"Type": "%s", "Properties": %s}},
                 "Outputs": {"Name": {"Value": {"Ref": "Principal"}}}}""".formatted(type, properties);
    }
}
