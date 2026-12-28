package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.NestedTemplates;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.ResourceStatus;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Several policy resources of one stack for one bucket, queue, topic or role: "If you apply one policy and then another
 * policy on the same resource, then the second policy becomes the last applied policy."
 * (https://repost.aws/knowledge-center/cloudformation-delete-policy-error)
 *
 * <p>That page names {@code AWS::S3::BucketPolicy}, but no page of AWS says what happens to two for one bucket within
 * one stack. That Floci takes them, and that the stack's delete and an update that removes both end well, is a choice.
 * So is that a nested stack can have one policy for a bucket.
 */
@QuarkusTest
class CloudFormationPoliciesOfOneTargetIntegrationTest {

    private static final String BUCKET = """
            {"Resources": {"Shared": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%s"}}}}""";
    /** Its logical ID, further attributes, its bucket's name and the Sid of its one statement. */
    private static final String POLICY = """
            "%1$s": {"Type": "AWS::S3::BucketPolicy", %2$s "Properties": {"Bucket": "%3$s",
              "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Sid": "%4$s", "Effect": "Deny",
                "Principal": "*", "Action": "s3:GetObject", "Resource": "arn:aws:s3:::%3$s/*"}]}}}""";
    /** A resource that is there whether the policies are or not. */
    private static final String KEPT = """
            "Kept": {"Type": "AWS::CloudFormation::WaitConditionHandle"}""";
    private static final String NONE = "NoSuchBucketPolicy";
    private static final String LAST_APPLIED = "Last applied policy cannot be deleted. Please delete other policies "
            + "applied to this resource before deleting the last applied policy. See "
            + "https://repost.aws/knowledge-center/cloudformation-delete-policy-error";

    /** It has the bucket, which outlives the policies and shows what is left on it. */
    @RegisterExtension
    final CfnTestStack owner = new CfnTestStack("cfn-shared-policy-owner");
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-shared-policy");

    @BeforeEach
    void createTheBucket() {
        owner.create(BUCKET.formatted(bucket()));
    }

    // Catches: a second policy that fails with "already exists in stack", and a stack that cannot be deleted with two.
    @Test
    void aBucketMadeWithTwoPoliciesHasTheSecond() {
        stack.create("""
                {"Resources": {
                  "Logs": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%s-logs"}},
                  "First": {"Type": "AWS::S3::BucketPolicy", "Properties": {"Bucket": {"Ref": "Logs"},
                    "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Sid": "First", "Effect": "Deny",
                      "Principal": "*", "Action": "s3:*",
                      "Resource": [{"Fn::GetAtt": ["Logs", "Arn"]}, {"Fn::Sub": "${Logs.Arn}/*"}],
                      "Condition": {"Bool": {"aws:SecureTransport": "false"}}}]}}},
                  "Second": {"Type": "AWS::S3::BucketPolicy", "DependsOn": "First",
                    "Properties": {"Bucket": {"Ref": "Logs"},
                    "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Sid": "Second", "Effect": "Allow",
                      "Principal": {"Service": "logging.s3.amazonaws.com"}, "Action": "s3:PutObject",
                      "Resource": {"Fn::Sub": "${Logs.Arn}/*"}}]}}}
                }}""".formatted(stack.name()));

        assertEquals("Second", policyOf(stack.name() + "-logs"));

        CfnStackWaits.deleteStack(stack.name());
        assertEquals("NoSuchBucket", policyOf(stack.name() + "-logs"));
    }

    // Catches: a policy that does not win where it is written last, and one that stays on the bucket when both go.
    @ParameterizedTest
    @CsvSource({"'', First, Second", "Second, '', First", "'', '', First Second"})
    void thePolicyWrittenLastIsTheBucketsUntilTheStackGoes(String beforeFirst, String beforeSecond, String last) {
        stack.create(template(policy("First", after(beforeFirst), "First"),
                policy("Second", after(beforeSecond), "Second")));

        assertHasOneOf(last.split(" "), policy());

        CfnStackWaits.deleteStack(stack.name());
        assertEquals(NONE, policy());
    }

    // Catches: a second policy for a bucket taken in a nested stack.
    @Test
    void aNestedStackIsNotMadeWithTwoPoliciesForABucket() {
        try {
            stack.create(root("before", "", policy("First", "", "First"), policy("Second", after("First"), "Second")),
                    "ROLLBACK_COMPLETE");

            assertSecondIsRefusedInTheNestedStack(ResourceStatus.CREATE_FAILED);
            assertEquals(NONE, policy());
        } finally {
            NestedTemplates.delete(templates("before"));
        }
    }

    // Catches: a bucket of a nested stack that has the policy a failed update added after the root went back.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anUpdateOfANestedStackAddsNoSecondPolicyForABucket(boolean disableRollback) {
        String one = root("before", "", policy("First", "", "First"));
        String failing = POLICY.formatted("Failing", after("Child"), stack.name() + "-missing", "Failing");
        String both = root("after", "," + failing, policy("First", "", "First"),
                policy("Second", after("First"), "Second"));
        try {
            stack.create(one);
            if (disableRollback) {
                stack.updateWithoutRollback(both, "UPDATE_FAILED");
                assertEquals("First", policy());
                stack.rollBack();
            } else {
                stack.update(both, "UPDATE_ROLLBACK_COMPLETE");
            }

            assertSecondIsRefusedInTheNestedStack(ResourceStatus.CREATE_FAILED);
            assertEquals("First", policy());
        } finally {
            NestedTemplates.delete(templates("before"));
            NestedTemplates.delete(templates("after"));
        }
    }

    // Catches: a second policy taken where the update is sent to the nested stack itself, where the one policy only
    // gets another logical ID, or where that of another bucket moves.
    @ParameterizedTest
    @ValueSource(strings = {"added", "renamed", "moved"})
    void anUpdateSentToANestedStackGivesABucketNoSecondPolicy(String change) {
        String other = "\"Other\": {\"Type\": \"AWS::S3::Bucket\"}";
        String first = policy("First", "", "First");
        String second = policy("Second", after("First"), "Second");
        String before = "moved".equals(change)
                ? root("before", "", other, first, onOther(second)) : root("before", "", first);
        try {
            stack.create(before);
            CloudFormationClient client = stack.client(CloudFormationClient.builder());
            String nested = stack.resources(stack.name()).get("Child");
            String template = "renamed".equals(change) ? template(policy("Second", "", "Second"))
                    : "moved".equals(change) ? template(other, first, second) : template(first, second);
            client.updateStack(request -> request.stackName(nested).templateBody(template));
            CfnStackWaits.awaitStatus(client, nested, "UPDATE_ROLLBACK_COMPLETE");

            assertSecondIsRefusedInTheNestedStack("moved".equals(change) ? ResourceStatus.UPDATE_FAILED
                    : ResourceStatus.CREATE_FAILED);
            assertEquals("First", policy());
        } finally {
            NestedTemplates.delete(templates("before"));
        }
    }

    // Catches: a removal that takes the other policy off, and one that keeps the removed resource.
    @Test
    void theOlderPolicyGoesWithoutTheNewerOne() {
        createBoth();

        stack.update(template(policy("Second", "", "Second")), "UPDATE_COMPLETE");

        assertEquals("Second", policy());
        assertEquals(Set.of("Kept", "Second"), stack.resources(stack.name()).keySet());
    }

    // Catches: a removal that leaves the bucket without a policy while the stack still has one for it.
    @Test
    void thePolicyAppliedLastStaysWhileTheStackHasAnother() {
        createBoth();

        stack.update(template(policy("First", "", "First")), "UPDATE_COMPLETE");

        assertEquals("Second", policy());
        assertEquals(List.of(LAST_APPLIED), failedDeletesOf("Second"));

        CfnStackWaits.deleteStack(stack.name());
        assertEquals(NONE, policy());
    }

    // Catches: a bucket that loses its policy to the removal of one of two others, once the one applied last has moved
    // to another bucket and its text stands there, which neither of the two wrote.
    @Test
    void aBucketKeepsThePolicyThatAnotherLeftWhileTheStackHasOneForIt() {
        String other = "\"Other\": {\"Type\": \"AWS::S3::Bucket\"}";
        String moved = policy("Moved", after("Third"), "Moved");
        stack.create(template(other, policy("First", "", "First"), policy("Third", after("First"), "Third"), moved));
        assertEquals("Moved", policy());
        String elsewhere = onOther(moved);

        stack.update(template(other, policy("First", "", "First"), policy("Third", after("First"), "Third"), elsewhere),
                "UPDATE_COMPLETE");
        assertEquals("Moved", policy());

        stack.update(template(other, policy("First", "", "First"), elsewhere.replace("\"Third\"", "\"First\"")),
                "UPDATE_COMPLETE");
        assertEquals("Moved", policy());
        assertEquals(Set.of("Kept", "Other", "First", "Moved"), stack.resources(stack.name()).keySet());

        CfnStackWaits.deleteStack(stack.name());
        assertEquals(NONE, policy());
    }

    // Catches: a bucket that loses a policy put by hand while the stack still has one for it.
    @Test
    void aBucketKeepsAPolicyPutByHandWhileTheStackHasOneForIt() {
        createBoth();
        String byHand = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"ByHand\",\"Effect\":\"Deny\","
                + "\"Principal\":\"*\",\"Action\":\"s3:GetObject\",\"Resource\":\"arn:aws:s3:::" + bucket() + "/*\"}]}";
        owner.client(S3Client.builder()).putBucketPolicy(request -> request.bucket(bucket()).policy(byHand));

        stack.update(template(policy("First", "", "First")), "UPDATE_COMPLETE");
        assertEquals("ByHand", policy());

        CfnStackWaits.deleteStack(stack.name());
        assertEquals(NONE, policy());
    }

    // Catches: an update that removes both and keeps the one applied last.
    @Test
    void bothPoliciesGoInOneUpdate() {
        createBoth();

        stack.update(template(), "UPDATE_COMPLETE");

        assertEquals(NONE, policy());
        assertEquals(Set.of("Kept"), stack.resources(stack.name()).keySet());
        assertEquals(List.of(), failedDeletesOf("Second"));
    }

    // Catches: a rollback that writes the older policy over the newer one, which the bucket had before the update.
    @Test
    void theOlderPolicyIsWrittenOverTheNewerOneUntilTheUpdateFails() {
        createBoth();
        String changed = policy("First", "", "Changed");
        String second = policy("Second", after("First"), "Second");

        stack.update(template(changed, second + CfnStackWaits.failingResourceAfter("First")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("Second", policy());

        stack.update(template(changed, second), "UPDATE_COMPLETE");
        assertEquals("Changed", policy());
    }

    // Catches: a rollback that stops at the policy one of the two had, not at what the bucket had.
    @Test
    void aFailedUpdateOfBothPoliciesIsTakenBack() {
        createBoth();

        stack.update(template(policy("First", "", "ChangedFirst"), policy("Second", after("First"), "ChangedSecond")
                + CfnStackWaits.failingResourceAfter("Second")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("Second", policy());

        stack.update(template(policy("Second", "", "Second")), "UPDATE_COMPLETE");
        assertEquals("Second", policy());
    }

    // Catches: the rollback of the new policy that takes the former one off the bucket.
    @Test
    void aFailedUpdateThatAddsAPolicyLeavesTheFormerOne() {
        stack.create(template(policy("First", "", "First")));

        stack.update(template(policy("First", "", "First"), policy("Second", "", "Second")
                + CfnStackWaits.failingResourceAfter("Second")), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("First", policy());
    }

    // Catches: a policy of a failed stack that stays on a bucket from outside it.
    @ParameterizedTest
    @CsvSource({"'', First", "Second, ''", "'', ''"})
    void aFailedCreateLeavesNoPolicy(String beforeFirst, String beforeSecond) {
        stack.create(template(policy("First", after(beforeFirst), "First"),
                policy("Second", after(beforeSecond), "Second") + CfnStackWaits.failingResourceAfter("First")
                        .replace("\"DependsOn\": \"First\"", "\"DependsOn\": [\"First\", \"Second\"]")),
                "ROLLBACK_COMPLETE");

        assertEquals(NONE, policy());
    }

    // Catches: a new logical ID for the same policy that is refused, or whose old resource takes the policy with it.
    @Test
    void aPolicyKeepsItsBucketUnderANewLogicalId() {
        stack.create(template(policy("First", "", "Same")));

        stack.update(template(policy("Renamed", "", "Same")), "UPDATE_COMPLETE");

        assertEquals("Same", policy());
        assertEquals(Set.of("Kept", "Renamed"), stack.resources(stack.name()).keySet());
    }

    // Guard for the other types the article names. AWS generates their identifiers, so no claim refuses them.
    @Test
    void aQueueATopicAndARoleHaveTheSecondOfTheirPolicies() {
        String target = """
                "Queue": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "%1$s"}},
                "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "%1$s"}},
                "Role": {"Type": "AWS::IAM::Role", "Properties": {"RoleName": "%1$s", "AssumeRolePolicyDocument": {
                  "Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "sts:AssumeRole",
                    "Principal": {"Service": "lambda.amazonaws.com"}}]}}}""".formatted(stack.name());
        stack.create("{\"Resources\": {" + String.join(",", target, policies("First", ""),
                policies("Second", "First")) + "}}");

        assertEquals("Second", sidOf(sqs().getQueueAttributes(request -> request.queueUrl(queueUrl())
                .attributeNames(QueueAttributeName.POLICY)).attributes().get(QueueAttributeName.POLICY)));
        assertEquals("Second", sidOf(sns().getTopicAttributes(request -> request.topicArn(
                stack.resources(stack.name()).get("Topic"))).attributes().get("Policy")));
        assertEquals("Second", sidOf(URLDecoder.decode(stack.client(IamClient.builder())
                .getRolePolicy(request -> request.roleName(stack.name()).policyName("shared")).policyDocument(),
                StandardCharsets.UTF_8)));

        CfnStackWaits.deleteStack(stack.name());
    }

    /** The policies of the queue, the topic and the role whose logical IDs and Sids start with {@code name}. */
    private static String policies(String name, String after) {
        String document = """
                {"Version": "2012-10-17", "Statement": [{"Sid": "%s", "Effect": "Allow", %s "Action": "%s",
                  "Resource": "*"}]}""";
        String everyone = "\"Principal\": {\"AWS\": {\"Ref\": \"AWS::AccountId\"}},";
        return """
                "%1$sQueue": {"Type": "AWS::SQS::QueuePolicy", %2$s "Properties": {"Queues": [{"Ref": "Queue"}],
                  "PolicyDocument": %3$s}},
                "%1$sTopic": {"Type": "AWS::SNS::TopicPolicy", %4$s "Properties": {"Topics": [{"Ref": "Topic"}],
                  "PolicyDocument": %5$s}},
                "%1$sRole": {"Type": "AWS::IAM::Policy", %6$s "Properties": {"Roles": [{"Ref": "Role"}],
                  "PolicyName": "shared", "PolicyDocument": %7$s}}""".formatted(name,
                after.isEmpty() ? "" : after(after + "Queue"), document.formatted(name, everyone, "sqs:SendMessage"),
                after.isEmpty() ? "" : after(after + "Topic"), document.formatted(name, everyone, "sns:Publish"),
                after.isEmpty() ? "" : after(after + "Role"), document.formatted(name, "", "s3:ListAllMyBuckets"));
    }

    private static void assertHasOneOf(String[] expected, String actual) {
        assertTrue(Set.of(expected).contains(actual), actual);
    }

    private void createBoth() {
        stack.create(template(policy("First", "", "First"), policy("Second", after("First"), "Second")));
        assertEquals("Second", policy());
    }

    private static String template(String... policies) {
        return "{\"Resources\": {" + KEPT + (policies.length == 0 ? "" : ",") + String.join(",", policies) + "}}";
    }

    private String policy(String logicalId, String attributes, String sid) {
        return POLICY.formatted(logicalId, attributes, bucket(), sid);
    }

    /** {@code policy} for the bucket Other of the stack. */
    private String onOther(String policy) {
        return policy.replace("\"Bucket\": \"" + bucket() + "\"", "\"Bucket\": {\"Ref\": \"Other\"}")
                .replace("\"arn:aws:s3:::" + bucket() + "/*\"", "{\"Fn::Sub\": \"${Other.Arn}/*\"}");
    }

    private static String after(String logicalId) {
        return logicalId.isEmpty() ? "" : "\"DependsOn\": \"" + logicalId + "\",";
    }

    private String bucket() {
        return owner.name() + "-shared";
    }

    private String policy() {
        return policyOf(bucket());
    }

    /** The Sid of the one statement on the bucket, or S3's error code when it has no policy. */
    private String policyOf(String bucket) {
        try {
            return sidOf(owner.client(S3Client.builder()).getBucketPolicy(request -> request.bucket(bucket)).policy());
        } catch (S3Exception e) {
            return e.awsErrorDetails().errorCode();
        }
    }

    private static String sidOf(String policy) {
        return policy.replaceAll("(?s).*\"Sid\": ?\"(\\w+)\".*", "$1");
    }

    private List<String> failedDeletesOf(String logicalId) {
        return reasonsOf(stack.name(), logicalId, ResourceStatus.DELETE_FAILED);
    }

    private List<String> reasonsOf(String stackName, String logicalId, ResourceStatus status) {
        return stack.client(CloudFormationClient.builder())
                .describeStackEvents(request -> request.stackName(stackName)).stackEvents().stream()
                .filter(event -> logicalId.equals(event.logicalResourceId()) && event.resourceStatus() == status)
                .map(StackEvent::resourceStatusReason).toList();
    }

    /**
     * The template of a stack with one nested in it, Child, that has the {@code policies}. Each {@code version} has a
     * URL of its own, as the stack reads the one of the version it goes back to again.
     */
    private String root(String version, String more, String... policies) {
        return """
                {"Resources": {"Child": {"Type": "AWS::CloudFormation::Stack",
                  "Properties": {"TemplateURL": "%s"}}%s}}"""
                .formatted(NestedTemplates.host(templates(version), template(policies)), more);
    }

    private String templates(String version) {
        return stack.name() + "-" + version;
    }

    private void assertSecondIsRefusedInTheNestedStack(ResourceStatus failed) {
        String nested = stack.client(CloudFormationClient.builder())
                .describeStackEvents(request -> request.stackName(stack.name())).stackEvents().stream()
                .filter(event -> "Child".equals(event.logicalResourceId()))
                .map(StackEvent::physicalResourceId).filter(id -> id != null && id.startsWith("arn:"))
                .findFirst().orElseThrow();
        assertEquals(List.of(bucket() + " already exists in stack " + nested),
                reasonsOf(nested, "Second", failed));
    }

    private String queueUrl() {
        return stack.resources(stack.name()).get("Queue");
    }

    private SqsClient sqs() {
        return stack.client(SqsClient.builder());
    }

    private SnsClient sns() {
        return stack.client(SnsClient.builder());
    }
}
