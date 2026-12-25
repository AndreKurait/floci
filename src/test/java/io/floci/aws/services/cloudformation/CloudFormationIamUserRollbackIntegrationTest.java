package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AttachedPolicy;
import software.amazon.awssdk.services.iam.model.Group;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.iam.model.Tag;
import software.amazon.awssdk.services.iam.model.User;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a failed update of an {@code AWS::IAM::User} leaves on the user once the stack rolls back. */
@QuarkusTest
class CloudFormationIamUserRollbackIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {
              "B1": {"Type": "AWS::IAM::ManagedPolicy", "Properties": {"ManagedPolicyName": "%1$s-b1",
                "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Action": "s3:ListBucket", "Resource": "*"}]}}},
              "B2": {"Type": "AWS::IAM::ManagedPolicy", "Properties": {"ManagedPolicyName": "%1$s-b2",
                "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Action": "s3:ListBucket", "Resource": "*"}]}}},
              "User": {"Type": "AWS::IAM::User", "Properties": {"UserName": "%1$s-u", %2$s}}%3$s
            }}""";

    private static final String BEFORE = """
            "Path": "/before/",
            "PermissionsBoundary": {"Ref": "B1"},
            "Groups": ["%1$s-g1"],
            "ManagedPolicyArns": ["arn:aws:iam::aws:policy/ReadOnlyAccess"],
            "Policies": [{"PolicyName": "inline", "PolicyDocument": {"Version": "2012-10-17", "Statement": [
              {"Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"}]}}],
            "Tags": [{"Key": "team", "Value": "before"}]""";

    private static final String AFTER = """
            "Path": "/after/",
            "PermissionsBoundary": {"Ref": "B2"},
            "Groups": ["%1$s-g2"],
            "ManagedPolicyArns": ["arn:aws:iam::aws:policy/PowerUserAccess"],
            "Policies": [{"PolicyName": "inline", "PolicyDocument": {"Version": "2012-10-17", "Statement": [
              {"Effect": "Allow", "Action": "s3:PutObject", "Resource": "*"}]}}],
            "Tags": [{"Key": "team", "Value": "after"}, {"Key": "added", "Value": "yes"}]""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-user-rollback");

    @Test
    void failedUpdateGivesTheUserItsPathBoundaryGroupsPoliciesAndTagsBack() {
        IamClient iam = stack.client(IamClient.builder());
        iam.createGroup(request -> request.groupName(stack.name() + "-g1"));
        iam.createGroup(request -> request.groupName(stack.name() + "-g2"));
        stack.create(TEMPLATE.formatted(stack.name(), BEFORE.formatted(stack.name()), ""));

        stack.update(TEMPLATE.formatted(stack.name(), AFTER.formatted(stack.name()),
                        CfnStackWaits.failingResourceAfter("User")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a failed update of a user that rolled back to UPDATE_ROLLBACK_FAILED, or rolled back while the
        // user kept the path, permissions boundary, group, managed policy, inline policy or tags the update gave
        // it, so the user held the access of a template that never finished.
        StackResourceDetail resource = stack.client(CloudFormationClient.builder()).describeStackResource(request ->
                request.stackName(stack.name()).logicalResourceId("User")).stackResourceDetail();
        assertEquals("CREATE_COMPLETE", resource.resourceStatusAsString(), resource.resourceStatusReason());
        String userName = stack.name() + "-u";
        User user = iam.getUser(request -> request.userName(userName)).user();
        assertEquals("/before/", user.path());
        String boundary = user.permissionsBoundary().permissionsBoundaryArn();
        assertTrue(boundary.endsWith(":policy/" + stack.name() + "-b1"), boundary);
        assertEquals(Map.of("team", "before"),
                user.tags().stream().collect(Collectors.toMap(Tag::key, Tag::value)));
        assertEquals(List.of(stack.name() + "-g1"), iam.listGroupsForUser(request -> request.userName(userName))
                .groups().stream().map(Group::groupName).toList());
        assertEquals(List.of("ReadOnlyAccess"), iam.listAttachedUserPolicies(request -> request.userName(userName))
                .attachedPolicies().stream().map(AttachedPolicy::policyName).toList());
        String inline = URLDecoder.decode(iam.getUserPolicy(request -> request.userName(userName)
                .policyName("inline")).policyDocument(), StandardCharsets.UTF_8);
        assertTrue(inline.contains("s3:GetObject") && !inline.contains("s3:PutObject"), inline);
    }

    @Test
    void failedUpdateTakesOffTheConsolePasswordItCreated() {
        String withoutPassword = "\"Path\": \"/before/\"";
        stack.create(TEMPLATE.formatted(stack.name(), withoutPassword, ""));
        IamClient iam = stack.client(IamClient.builder());
        String userName = stack.name() + "-u";

        stack.update(TEMPLATE.formatted(stack.name(), withoutPassword
                + ", \"LoginProfile\": {\"Password\": \"Tr0ub4dor&3-fixture\"}",
                CfnStackWaits.failingResourceAfter("User")), "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a rollback that left the console password the failed update gave a user who had none.
        assertThrows(NoSuchEntityException.class, () -> iam.getLoginProfile(request -> request.userName(userName)));
    }

    @Test
    void failedUpdateThatDroppedTheConsolePasswordRestoresTheRestAndReportsTheRollbackFailed() {
        String withPassword = "\"Path\": \"/before/\", \"LoginProfile\": {\"Password\": \"Tr0ub4dor&3-fixture\"}";
        stack.create(TEMPLATE.formatted(stack.name(), withPassword, ""));
        IamClient iam = stack.client(IamClient.builder());
        String userName = stack.name() + "-u";

        stack.update(TEMPLATE.formatted(stack.name(), "\"Path\": \"/after/\"",
                CfnStackWaits.failingResourceAfter("User")), "UPDATE_ROLLBACK_FAILED");

        // Catches: a rollback that reports UPDATE_ROLLBACK_COMPLETE for a user whose console password the update
        // deleted and the rollback cannot bring back, or one that gives up on the path because of it.
        StackResourceDetail resource = stack.client(CloudFormationClient.builder()).describeStackResource(request ->
                request.stackName(stack.name()).logicalResourceId("User")).stackResourceDetail();
        assertEquals("UPDATE_FAILED", resource.resourceStatusAsString());
        assertTrue(resource.resourceStatusReason().contains("console password"), resource.resourceStatusReason());
        assertEquals("/before/", iam.getUser(request -> request.userName(userName)).user().path());
    }
}
