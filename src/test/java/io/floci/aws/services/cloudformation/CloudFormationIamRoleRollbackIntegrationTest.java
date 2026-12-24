package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AttachedPolicy;
import software.amazon.awssdk.services.iam.model.Role;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a failed update of an {@code AWS::IAM::Role} leaves on the role once the stack rolls back,
 * when the role itself updated and a resource after it failed.
 */
@QuarkusTest
class CloudFormationIamRoleRollbackIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {
              "B1": {"Type": "AWS::IAM::ManagedPolicy", "Properties": {"ManagedPolicyName": "%1$s-b1",
                "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Action": "s3:ListBucket", "Resource": "*"}]}}},
              "B2": {"Type": "AWS::IAM::ManagedPolicy", "Properties": {"ManagedPolicyName": "%1$s-b2",
                "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Action": "s3:ListBucket", "Resource": "*"}]}}},
              "Role": {"Type": "AWS::IAM::Role", "Properties": {"RoleName": "%1$s-r", %2$s}}%3$s
            }}""";

    private static final String BEFORE = """
            "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [
              {"Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "sts:AssumeRole"}]},
            "PermissionsBoundary": {"Ref": "B1"},
            "ManagedPolicyArns": ["arn:aws:iam::aws:policy/ReadOnlyAccess"],
            "Policies": [{"PolicyName": "inline", "PolicyDocument": {"Version": "2012-10-17", "Statement": [
              {"Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"}]}}]""";

    private static final String AFTER = """
            "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [
              {"Effect": "Allow", "Principal": {"Service": "events.amazonaws.com"}, "Action": "sts:AssumeRole"}]},
            "PermissionsBoundary": {"Ref": "B2"},
            "ManagedPolicyArns": ["arn:aws:iam::aws:policy/PowerUserAccess"],
            "Policies": [{"PolicyName": "inline", "PolicyDocument": {"Version": "2012-10-17", "Statement": [
              {"Effect": "Allow", "Action": "s3:PutObject", "Resource": "*"}]}}]""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-role-rollback");

    @Test
    void failedUpdateGivesTheRoleItsTrustPolicyBoundaryAndPoliciesBack() {
        stack.create(TEMPLATE.formatted(stack.name(), BEFORE, ""));

        stack.update(TEMPLATE.formatted(stack.name(), AFTER, CfnStackWaits.failingResourceAfter("Role")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a failed update of a role that rolled back to UPDATE_ROLLBACK_FAILED, or rolled back while
        // the role stayed trusted by the service the update named, kept the boundary or the policies it chose,
        // so the role held the access of a template that never finished.
        IamClient iam = stack.client(IamClient.builder());
        String roleName = stack.name() + "-r";
        Role role = iam.getRole(request -> request.roleName(roleName)).role();
        String trust = URLDecoder.decode(role.assumeRolePolicyDocument(), StandardCharsets.UTF_8);
        assertTrue(trust.contains("lambda.amazonaws.com") && !trust.contains("events.amazonaws.com"), trust);
        String boundary = role.permissionsBoundary().permissionsBoundaryArn();
        assertTrue(boundary.endsWith(":policy/" + stack.name() + "-b1"), boundary);
        assertEquals(List.of("ReadOnlyAccess"), iam.listAttachedRolePolicies(request -> request.roleName(roleName))
                .attachedPolicies().stream().map(AttachedPolicy::policyName).toList());
        String inline = URLDecoder.decode(iam.getRolePolicy(request -> request.roleName(roleName)
                .policyName("inline")).policyDocument(), StandardCharsets.UTF_8);
        assertTrue(inline.contains("s3:GetObject") && !inline.contains("s3:PutObject"), inline);
    }
}
