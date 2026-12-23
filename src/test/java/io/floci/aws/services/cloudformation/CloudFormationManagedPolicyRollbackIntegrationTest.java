package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.PolicyVersion;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a failed update of an {@code AWS::IAM::ManagedPolicy} leaves on the policy once the stack rolls back. */
@QuarkusTest
class CloudFormationManagedPolicyRollbackIntegrationTest {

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
              "P": {"Type": "AWS::IAM::ManagedPolicy", "Properties": {
                "ManagedPolicyName": "%1$s-pol",
                "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Action": "%2$s", "Resource": "*"}]},
                "Roles": %3$s
              }}%4$s
            }}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-managed-policy-rollback");

    @Test
    void failedUpdateRestoresTheDefaultVersionAndTheAttachedRole() {
        stack.create(TEMPLATE.formatted(stack.name(), "s3:GetObject", "[{\"Ref\": \"RA\"}]", ""));
        IamClient iam = stack.client(IamClient.builder());
        String arn = assertPolicyIntact(null, "CREATE_COMPLETE");

        stack.update(TEMPLATE.formatted(stack.name(), "s3:PutObject", "[{\"Ref\": \"RB\"}]",
                CfnStackWaits.failingResourceAfter("P")), "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a failed update of a managed policy that rolled back with the new document as the default
        // version and the new role holding it, or with the role the template had before no longer attached.
        assertPolicyIntact(arn, "CREATE_COMPLETE");
        assertEquals("v1", iam.getPolicy(request -> request.policyArn(arn)).policy().defaultVersionId());
        assertEquals(List.of("v1"), iam.listPolicyVersions(request -> request.policyArn(arn)).versions().stream()
                .map(PolicyVersion::versionId).toList());
        assertEquals(List.of(stack.name() + "-ra"), iam.listEntitiesForPolicy(request -> request.policyArn(arn))
                .policyRoles().stream().map(role -> role.roleName()).toList());
        String document = document(iam.getPolicyVersion(request -> request.policyArn(arn).versionId("v1"))
                .policyVersion().document());
        assertTrue(document.contains("s3:GetObject") && !document.contains("s3:PutObject"), document);
    }

    @Test
    void failedUpdateBringsBackTheVersionItPrunedToStayUnderTheCap() {
        String[] actions = {"s3:GetObject", "s3:PutObject", "s3:DeleteObject", "s3:ListBucket", "s3:GetBucketAcl"};
        stack.create(TEMPLATE.formatted(stack.name(), actions[0], "[{\"Ref\": \"RA\"}]", ""));
        for (int i = 1; i < actions.length; i++) {
            stack.update(TEMPLATE.formatted(stack.name(), actions[i], "[{\"Ref\": \"RA\"}]", ""), "UPDATE_COMPLETE");
        }
        IamClient iam = stack.client(IamClient.builder());
        String arn = assertPolicyIntact(null, "UPDATE_COMPLETE");
        assertEquals(5, iam.listPolicyVersions(request -> request.policyArn(arn)).versions().size());

        stack.update(TEMPLATE.formatted(stack.name(), "s3:GetObjectTagging", "[{\"Ref\": \"RA\"}]",
                CfnStackWaits.failingResourceAfter("P")), "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a rollback that kept the policy at four versions, losing the oldest document for good, or
        // that left the version the failed update published as one of the five.
        assertPolicyIntact(arn, "UPDATE_COMPLETE");
        List<PolicyVersion> versions = iam.listPolicyVersions(request -> request.policyArn(arn)).versions();
        assertEquals(5, versions.size());
        List<String> documents = versions.stream().map(version -> document(iam.getPolicyVersion(request -> request
                .policyArn(arn).versionId(version.versionId())).policyVersion().document())).toList();
        for (String action : actions) {
            assertTrue(documents.stream().anyMatch(document -> document.contains(action + "\"")), action + " in "
                    + documents);
        }
        assertTrue(documents.stream().noneMatch(document -> document.contains("s3:GetObjectTagging")), documents.toString());
        PolicyVersion defaultVersion = versions.stream().filter(PolicyVersion::isDefaultVersion).findFirst()
                .orElseThrow();
        assertTrue(document(iam.getPolicyVersion(request -> request.policyArn(arn)
                .versionId(defaultVersion.versionId())).policyVersion().document()).contains("s3:GetBucketAcl"));
    }

    /** The policy has the status and ARN it had before the update, which it keeps by undoing the update itself. */
    private String assertPolicyIntact(String expectedArn, String expectedStatus) {
        StackResourceDetail resource = stack.client(CloudFormationClient.builder()).describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId("P")).stackResourceDetail();
        assertEquals(expectedStatus, resource.resourceStatusAsString(), resource.resourceStatusReason());
        if (expectedArn != null) {
            assertEquals(expectedArn, resource.physicalResourceId());
        }
        return resource.physicalResourceId();
    }

    private static String document(String encoded) {
        return URLDecoder.decode(encoded, StandardCharsets.UTF_8);
    }
}
