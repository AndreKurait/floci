package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** An {@code AWS::S3::BucketPolicy} whose {@code Bucket} an update changes, which replaces it. */
@QuarkusTest
class CloudFormationS3BucketPolicyMoveIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {
              "One": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%1$s-one"}},
              "Two": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%1$s-two"}}%2$s
            }}""";
    /** Its logical id, further attributes, and its bucket. The logical id is also the statement's Sid. */
    private static final String POLICY = """
            ,
              "%1$s": {"Type": "AWS::S3::BucketPolicy", %2$s "Properties": {
                "Bucket": {"Ref": "%3$s"},
                "PolicyDocument": {"Version": "2012-10-17", "Statement": [{
                  "Sid": "%1$s", "Effect": "Deny", "Principal": "*", "Action": "s3:GetObject",
                  "Resource": {"Fn::Sub": "${%3$s.Arn}/*"}}]}}}""";
    private static final String NONE = "NoSuchBucketPolicy";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-s3-policy-move");

    // Catches: a policy that stayed on the bucket its resource left, so whoever it let in or kept out stayed so.
    @Test
    void theBucketAPolicyLeavesLosesIt() {
        stack.create(template(policy("First", "", "One")));

        stack.update(template(policy("First", "", "Two")), "UPDATE_COMPLETE");

        assertPolicies(NONE, "First");
    }

    // Catches: UpdateReplacePolicy ignored. AWS keeps the policy on the old bucket then.
    @Test
    void aRetainedPolicyStaysOnTheBucketItsResourceLeft() {
        String retain = "\"UpdateReplacePolicy\": \"Retain\",";
        stack.create(template(policy("First", retain, "One")));

        stack.update(template(policy("First", retain, "Two")), "UPDATE_COMPLETE");

        assertPolicies("First", "First");
    }

    // Catches: the cleanup of the first policy clearing the one the second has written to its old bucket,
    // whichever of the two the update reaches first.
    @ParameterizedTest
    @ValueSource(strings = {"First", "Second"})
    void aBucketThatAnotherPolicyTakesOverKeepsThatPolicy(String updatedLast) {
        stack.create(template(policy("First", "", "One")));

        stack.update(template(policy("First", after("Second", updatedLast.equals("First")), "Two")
                + policy("Second", after("First", updatedLast.equals("Second")), "One")), "UPDATE_COMPLETE");

        assertPolicies("Second", "First");
    }

    // Catches: a failed move that ended in UPDATE_ROLLBACK_FAILED and left the policy on both buckets.
    @Test
    void aFailedMoveIsTakenBack() {
        stack.create(template(policy("First", "", "One")));

        stack.update(template(policy("First", "", "Two") + CfnStackWaits.failingResourceAfter("First")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertPolicies("First", NONE);
    }

    // Catches: a rollback that clears a bucket whose own policy the stack has already put back.
    @Test
    void aFailedSwapPutsBothPoliciesBack() {
        stack.create(template(policy("First", "", "One") + policy("Second", "", "Two")));

        stack.update(template(policy("First", "", "Two") + policy("Second", after("First", true), "One")
                + CfnStackWaits.failingResourceAfter("Second")), "UPDATE_ROLLBACK_COMPLETE");

        assertPolicies("First", "Second");
    }

    private String template(String policies) {
        return TEMPLATE.formatted(stack.name(), policies);
    }

    private static String policy(String logicalId, String attributes, String bucket) {
        return POLICY.formatted(logicalId, attributes, bucket);
    }

    private static String after(String logicalId, boolean applies) {
        return applies ? "\"DependsOn\": \"" + logicalId + "\"," : "";
    }

    private void assertPolicies(String one, String two) {
        assertEquals(one + " " + two, policyOn("one") + " " + policyOn("two"));
    }

    /** The Sid of the one statement on the bucket, or S3's error code when it has no policy. */
    private String policyOn(String bucket) {
        try {
            String policy = stack.client(S3Client.builder())
                    .getBucketPolicy(request -> request.bucket(stack.name() + "-" + bucket)).policy();
            return policy.replaceAll("(?s).*\"Sid\":\"(\\w+)\".*", "$1");
        } catch (S3Exception e) {
            return e.awsErrorDetails().errorCode();
        }
    }
}
