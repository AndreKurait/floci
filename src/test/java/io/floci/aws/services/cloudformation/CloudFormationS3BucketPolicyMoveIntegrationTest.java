package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.ResourceStatus;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterType;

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
    // whichever of the two the update reaches first, and a second policy that is refused for that bucket.
    @ParameterizedTest
    @ValueSource(strings = {"First", "Second"})
    void aBucketThatAnotherPolicyTakesOverKeepsThatPolicy(String updatedLast) {
        stack.create(template(policy("First", "", "One")));

        stack.update(template(policy("First", after("Second", updatedLast.equals("First")), "Two")
                + policy("Second", after("First", updatedLast.equals("Second")), "One")), "UPDATE_COMPLETE");

        assertPolicies("Second", "First");
    }

    // Catches: a rollback that clears the bucket of another policy, or fails as the secret that named the bucket has
    // changed and what it had is not known: the bucket the policy left still has it.
    @Test
    void aBucketTakenOverThroughASecretHasItsOwnPolicyAfterTheRollback() {
        SecretsManagerClient secrets = stack.client(SecretsManagerClient.builder());
        String secret = stack.name() + "-bucket";
        secrets.createSecret(request -> request.name(secret).secretString(stack.name() + "-one"));
        try {
            String policies = policyOfTheBucketIn("{{resolve:secretsmanager:" + secret + "}}")
                    + policy("Second", "", "Two");
            stack.create(template(policies));
            assertPolicies("First", "Second");
            secrets.putSecretValue(request -> request.secretId(secret).secretString(stack.name() + "-two"));

            stack.update(template(policies + CfnStackWaits.failingResourceAfter("First")), "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(stack.name() + "-two", movedTo("First"));
            assertPolicies("First", "Second");
        } finally {
            secrets.deleteSecret(request -> request.secretId(secret).forceDeleteWithoutRecovery(true));
        }
    }

    // Catches: a policy refused for the bucket that a changed parameter names, as another one of the stack has it.
    @Test
    void aBucketIsTakenOverThroughAParameter() {
        SsmClient ssm = stack.client(SsmClient.builder());
        String parameter = "/" + stack.name() + "/bucket";
        ssm.putParameter(request -> request.name(parameter).type(ParameterType.STRING).value(stack.name() + "-one"));
        try {
            String template = template(policyOfTheBucketIn("{{resolve:ssm:" + parameter + "}}")
                    + policy("Second", "", "Two"));
            stack.create(template);
            ssm.putParameter(request -> request.name(parameter).overwrite(true).value(stack.name() + "-two"));

            stack.update(template, "UPDATE_COMPLETE");

            assertPolicies(NONE, "First");
        } finally {
            ssm.deleteParameter(request -> request.name(parameter));
        }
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
        String swapped = policy("First", "", "Two") + policy("Second", after("First", true), "One");

        stack.update(template(swapped + CfnStackWaits.failingResourceAfter("Second")), "UPDATE_ROLLBACK_COMPLETE");
        assertPolicies("First", "Second");

        stack.update(template(swapped), "UPDATE_COMPLETE");
        assertPolicies("Second", "First");
    }

    private String template(String policies) {
        return TEMPLATE.formatted(stack.name(), policies);
    }

    private static String policy(String logicalId, String attributes, String bucket) {
        return POLICY.formatted(logicalId, attributes, bucket);
    }

    /** The policy First of the bucket that the dynamic {@code reference} names. */
    private static String policyOfTheBucketIn(String reference) {
        return policy("First", "\"DependsOn\": [\"One\", \"Two\"],", "One")
                .replace("{\"Ref\": \"One\"}", "\"" + reference + "\"")
                .replace("{\"Fn::Sub\": \"${One.Arn}/*\"}", "\"arn:aws:s3:::" + reference + "/*\"");
    }

    private static String after(String logicalId, boolean applies) {
        return applies ? "\"DependsOn\": \"" + logicalId + "\"," : "";
    }

    private void assertPolicies(String one, String two) {
        assertEquals(one + " " + two, policyOn("one") + " " + policyOn("two"));
    }

    /** The bucket that the last update gave the policy before it failed. */
    private String movedTo(String logicalId) {
        return stack.client(CloudFormationClient.builder())
                .describeStackEvents(request -> request.stackName(stack.name())).stackEvents().stream()
                .filter(event -> logicalId.equals(event.logicalResourceId())
                        && event.resourceStatus() == ResourceStatus.UPDATE_COMPLETE)
                .map(StackEvent::physicalResourceId).filter(bucket -> !bucket.endsWith("-one"))
                .findFirst().orElse(null);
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
