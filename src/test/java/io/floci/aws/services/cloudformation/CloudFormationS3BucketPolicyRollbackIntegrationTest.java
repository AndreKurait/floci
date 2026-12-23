package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;
import software.amazon.awssdk.services.s3.S3Client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a failed update of an {@code AWS::S3::BucketPolicy} leaves on the bucket once the stack rolls back. */
@QuarkusTest
class CloudFormationS3BucketPolicyRollbackIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {
              "Bucket": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%1$s"}},
              "Policy": {"Type": "AWS::S3::BucketPolicy", "Properties": {
                "Bucket": {"Ref": "Bucket"},
                "PolicyDocument": {"Version": "2012-10-17", "Statement": [{
                  "Sid": "%2$s", "Effect": "%3$s", "Principal": {"AWS": "arn:aws:iam::000000000000:root"},
                  "Action": "s3:GetObject", "Resource": "arn:aws:s3:::%1$s/*"}]}
              }}%4$s
            }}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-s3-policy-rollback");

    @Test
    void failedUpdateRestoresThePolicyTheStackHadBefore() {
        String bucket = stack.name() + "-bucket";
        stack.create(TEMPLATE.formatted(bucket, "Original", "Allow", ""));
        CloudFormationClient cfn = stack.client(CloudFormationClient.builder());
        S3Client s3 = stack.client(S3Client.builder());

        stack.update(TEMPLATE.formatted(bucket, "Attempted", "Deny", CfnStackWaits.failingResourceAfter("Policy")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a failed update of a bucket policy rolled back to UPDATE_ROLLBACK_FAILED, or rolled back
        // while the bucket kept the policy the update wrote, so the access the update changed stayed changed.
        StackResourceDetail resource = cfn.describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId("Policy")).stackResourceDetail();
        assertEquals("UPDATE_COMPLETE", resource.resourceStatusAsString(), resource.resourceStatusReason());
        String policy = s3.getBucketPolicy(request -> request.bucket(bucket)).policy();
        assertTrue(policy.contains("Original") && policy.contains("Allow"), policy);
        assertFalse(policy.contains("Attempted") || policy.contains("Deny"), policy);
    }
}
