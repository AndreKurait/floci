package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;
import software.amazon.awssdk.services.iam.IamClient;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a failed update of an {@code AWS::IAM::Policy} leaves on the roles and users once the stack rolls back. */
@QuarkusTest
class CloudFormationIamPolicyRollbackIntegrationTest {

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
    final CfnTestStack stack = new CfnTestStack("cfn-iam-policy-rollback");

    @Test
    void failedUpdateGivesEveryPrincipalItsOldPolicyBackAndTakesOffWhatTheUpdateAdded() {
        String policy = stack.name() + "-pol";
        stack.create(TEMPLATE.formatted(stack.name(), policy, "s3:GetObject",
                "[{\"Ref\": \"RA\"}]", "[{\"Ref\": \"U\"}]", ""));
        IamClient iam = stack.client(IamClient.builder());
        assertTrue(document(iam.getRolePolicy(request -> request.roleName(stack.name() + "-ra").policyName(policy))
                .policyDocument()).contains("s3:GetObject"));

        stack.update(TEMPLATE.formatted(stack.name(), policy, "s3:PutObject",
                "[{\"Ref\": \"RB\"}]", "[{\"Ref\": \"U2\"}]", CfnStackWaits.failingResourceAfter("P")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a failed update of an inline policy that rolled back with the role and user no longer
        // holding the policy, or with the new role and user holding the document the update wrote.
        assertPolicyRestored(policy);
        assertEquals(List.of(policy), iam.listRolePolicies(request -> request.roleName(stack.name() + "-ra"))
                .policyNames());
        String role = document(iam.getRolePolicy(request -> request.roleName(stack.name() + "-ra")
                .policyName(policy)).policyDocument());
        assertTrue(role.contains("s3:GetObject") && !role.contains("s3:PutObject"), role);
        String user = document(iam.getUserPolicy(request -> request.userName(stack.name() + "-u")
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

    private static String document(String encoded) {
        return URLDecoder.decode(encoded, StandardCharsets.UTF_8);
    }
}
