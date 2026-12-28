package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** An {@code AWS::S3::BucketPolicy} for a bucket that has a policy its stack did not write. */
@QuarkusTest
class CloudFormationS3ExistingBucketPolicyIntegrationTest {

    private static final String BUCKETS = """
            "One": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%1$s-one"}},
            "Two": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%1$s-two"}}""";
    private static final String DOCUMENT = """
            {"Version": "2012-10-17", "Statement": [{"Sid": "%s", "Effect": "Deny", "Principal": "*",
              "Action": "s3:GetObject", "Resource": "arn:aws:s3:::%s/*"}]}""";
    private static final String NONE = "NoSuchBucketPolicy";

    /** It has the buckets one and two. */
    @RegisterExtension
    final CfnTestStack owner = new CfnTestStack("cfn-s3-policy-owner");
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-s3-policy-exists");

    private String buckets;

    @BeforeEach
    void createTheBuckets() {
        buckets = BUCKETS.formatted(owner.name());
        owner.create(template(buckets));
    }

    // Catches: a create that overwrites the policy, and a rollback or a delete of the stack that takes it off.
    @Test
    void aRefusedCreateLeavesThePolicyOfTheBucket() {
        putPolicyByHand("one");

        assertRefused(policy("First", "one", "First"), "one");
        assertPolicies("ByHand", NONE);

        CfnStackWaits.deleteStack(stack.name());
        assertPolicies("ByHand", NONE);
    }

    // Catches: a stack that takes over, and then deletes, the policy of another stack.
    @Test
    void aStackDoesNotTakeOverThePolicyOfAnotherStack() {
        owner.update(template(buckets + "," + policy("Owners", "one", "Owners")), "UPDATE_COMPLETE");

        assertRefused(policy("First", "one", "First"), "one");
        CfnStackWaits.deleteStack(stack.name());
        assertPolicies("Owners", NONE);

        owner.update(template(buckets), "UPDATE_COMPLETE");
        stack.create(template(policy("First", "one", "First")));
        assertPolicies("First", NONE);
    }

    // Catches: an update that moves the policy to a bucket that has one, and a rollback that clears that bucket.
    @Test
    void aRefusedMoveLeavesBothBuckets() {
        putPolicyByHand("two");
        stack.create(template(policy("First", "one", "First")));

        stack.update(template(policy("First", "two", "First")), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(refusal("two"), CfnStackWaits.failedResourceReason(stack.name()));
        assertPolicies("First", "ByHand");

        s3().deleteBucketPolicy(request -> request.bucket(bucket("two")));
        stack.update(template(policy("First", "two", "First")), "UPDATE_COMPLETE");
        assertPolicies(NONE, "First");
    }

    // Catches: the next update, which deletes what a failed create left, taking the policy off.
    @Test
    void anUpdateAfterARefusedCreateThatWasKeptLeavesThePolicy() {
        putPolicyByHand("two");
        stack.create(template(policy("First", "one", "First")));

        stack.updateWithoutRollback(template(policy("First", "one", "First") + "," + policy("Second", "two", "Second")),
                "UPDATE_FAILED");
        assertPolicies("First", "ByHand");

        stack.updateWithoutRollback(template(policy("First", "one", "Changed")), "UPDATE_COMPLETE");
        assertPolicies("Changed", "ByHand");
    }

    // Guard, passes without the refusal: the policy of the stack stays the stack's when it is changed outside it.
    @Test
    void thePolicyOfTheStackIsStillUpdatedAfterItWasChangedOutside() {
        stack.create(template(policy("First", "one", "First")));
        putPolicyByHand("one");

        stack.update(template(policy("First", "one", "Changed")), "UPDATE_COMPLETE");

        assertPolicies("Changed", NONE);
    }

    /** Creates the stack with {@code policies}, which the policy on {@code bucket} has to fail. */
    private void assertRefused(String policies, String bucket) {
        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), stack.name(), template(policies),
                "ROLLBACK_COMPLETE");
        assertEquals(refusal(bucket), CfnStackWaits.failedResourceReason(stack.name()));
    }

    private String refusal(String bucket) {
        return "The bucket policy already exists on bucket " + bucket(bucket) + ".";
    }

    private void putPolicyByHand(String bucket) {
        s3().putBucketPolicy(request -> request.bucket(bucket(bucket))
                .policy(DOCUMENT.formatted("ByHand", bucket(bucket))));
    }

    private static String template(String resources) {
        return "{\"Resources\": {" + resources + "}}";
    }

    private String policy(String logicalId, String bucket, String sid) {
        return """
                "%s": {"Type": "AWS::S3::BucketPolicy", "Properties": {"Bucket": "%s", "PolicyDocument": %s}}"""
                .formatted(logicalId, bucket(bucket), DOCUMENT.formatted(sid, bucket(bucket)));
    }

    private String bucket(String name) {
        return owner.name() + "-" + name;
    }

    private void assertPolicies(String one, String two) {
        assertEquals(one + " " + two, policyOn("one") + " " + policyOn("two"));
    }

    /** The Sid of the one statement on the bucket, or S3's error code when it has no policy. */
    private String policyOn(String bucket) {
        try {
            return s3().getBucketPolicy(request -> request.bucket(bucket(bucket))).policy()
                    .replaceAll("(?s).*\"Sid\": ?\"(\\w+)\".*", "$1");
        } catch (S3Exception e) {
            return e.awsErrorDetails().errorCode();
        }
    }

    private S3Client s3() {
        return owner.client(S3Client.builder());
    }
}
