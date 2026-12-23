package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.Role;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What a failed update of an {@code AWS::IAM::InstanceProfile} leaves in the profile once the stack rolls back. */
@QuarkusTest
class CloudFormationInstanceProfileRollbackIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {
              "RA": {"Type": "AWS::IAM::Role", "Properties": {"RoleName": "%1$s-ra",
                "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Principal": {"Service": "ec2.amazonaws.com"}, "Action": "sts:AssumeRole"}]}
              }},
              "RB": {"Type": "AWS::IAM::Role", "Properties": {"RoleName": "%1$s-rb",
                "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Principal": {"Service": "ec2.amazonaws.com"}, "Action": "sts:AssumeRole"}]}
              }},
              "Profile": {"Type": "AWS::IAM::InstanceProfile", "Properties": {
                "InstanceProfileName": "%1$s-prof", "Roles": [{"Ref": "%2$s"}]
              }}%3$s
            }}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-profile-rollback");

    @Test
    void failedUpdateGivesTheProfileItsOldRoleBack() {
        stack.create(TEMPLATE.formatted(stack.name(), "RA", ""));
        CloudFormationClient cfn = stack.client(CloudFormationClient.builder());
        IamClient iam = stack.client(IamClient.builder());

        stack.update(TEMPLATE.formatted(stack.name(), "RB", CfnStackWaits.failingResourceAfter("Profile")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a failed update of an instance profile that rolled back to UPDATE_ROLLBACK_FAILED, or rolled
        // back while the profile kept the role the update put in it, so instances launched with the profile
        // took credentials of a role the stack no longer named.
        StackResourceDetail resource = cfn.describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId("Profile")).stackResourceDetail();
        assertEquals("UPDATE_COMPLETE", resource.resourceStatusAsString(), resource.resourceStatusReason());
        List<String> roles = iam.getInstanceProfile(request -> request.instanceProfileName(stack.name() + "-prof"))
                .instanceProfile().roles().stream().map(Role::roleName).toList();
        assertEquals(List.of(stack.name() + "-ra"), roles);
    }
}
