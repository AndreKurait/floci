package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.NestedTemplates;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Several policy resources of one stack for one bucket, queue, topic or role: "If you apply one policy and then another
 * policy on the same resource, then the second policy becomes the last applied policy."
 * (https://repost.aws/knowledge-center/cloudformation-delete-policy-error)
 *
 * <p>That page names {@code AWS::S3::BucketPolicy}, but no page of AWS says what happens to two for one bucket within
 * one stack. That Floci takes them, and that the stack's delete and an update that removes both end well, is a choice.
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

    private final List<String> hosted = new ArrayList<>();

    @BeforeEach
    void createTheBucket() {
        owner.create(BUCKET.formatted(bucket()));
    }

    @AfterEach
    void deleteTheTemplates() {
        hosted.forEach(NestedTemplates::delete);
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

    // Catches: a bucket of a nested stack that keeps a policy of a failed update once its root went back. Each of the
    // templates is the Sids of First, Second and New, the last also of the update after that one.
    @ParameterizedTest
    @CsvSource({
        "a - -, a - n, '',    true,  a",
        "a - -, a - n, a - m, true,  a",
        "a - -, b - -, '',    true,  a",
        "a s -, b s -, '',    true,  s",
        "a s -, b s -, a s -, true,  s",
        "a s -, a s n, a s m, true,  s",
        "a - -, a - n, '',    false, a",
        "a s -, b s n, '',    false, s"})
    void aBucketOfANestedStackHasItsPolicyAgainOnceTheRootWentBack(String stable, String failed, String failedNext,
                                                                   boolean disableRollback, String expected) {
        List<String> updates = Stream.of(failed, failedNext).filter(sids -> !sids.isEmpty()).toList();
        stack.create(root(nested("Child", template(policies(stable)))));
        for (String sids : updates) {
            fail(root(nested("Child", template(policies(sids))), failing("Child")), disableRollback);
        }
        if (disableRollback) {
            stack.rollBack();
        }

        assertEquals(expected, policy());
        assertEquals(policies(stable).length + 1, stack.resources(nestedStack()).size());
    }

    // Catches: the same where the nested stack is in another one, where its own update failed, and where the failed
    // update made it.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aBucketOfAStackFurtherDownHasItsPolicyAgainOnceTheRootWentBack(boolean disableRollback) {
        stack.create(root(nested("Child", root(nested("Inner", template(policies("a s -")))))));

        fail(root(nested("Child", root(nested("Inner", template(policies("b s n"))))), failing("Child")),
                disableRollback);
        if (disableRollback) {
            assertEquals("n", policy());
            stack.rollBack();
        }

        assertEquals("s", policy());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aBucketOfANestedStackWhoseOwnUpdateFailedHasItsPolicyAgain(boolean disableRollback) {
        stack.create(root(nested("Child", template(policies("a s -")))));

        fail(root(nested("Child", template(String.join(",", policies("b s n")), failing("New")))), disableRollback);
        if (disableRollback) {
            stack.rollBack();
        }

        assertEquals("s", policy());
        assertEquals(Set.of("Kept", "First", "Second"), stack.resources(nestedStack()).keySet());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aBucketOfANestedStackThatTheFailedUpdateMadeHasNoPolicy(boolean disableRollback) {
        stack.create(template());

        fail(template(nested("Child", template(policies("a s -"))), failing("Child")), disableRollback);
        if (disableRollback) {
            assertEquals("s", policy());
            stack.rollBack();
        }

        assertEquals(NONE, policy());
        assertEquals(Set.of("Kept"), stack.resources(stack.name()).keySet());
    }

    // Catches: a nested stack without a bucket policy that is not what it was once its root went back.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aNestedStackWithoutABucketPolicyIsAsItWasOnceTheRootWentBack(boolean disableRollback) {
        String queue = """
                "%s": {"Type": "AWS::SQS::Queue", "Properties": {"DelaySeconds": %d}}""";
        stack.create(root(nested("Child", root(queue.formatted("Queue", 5)))));

        fail(root(nested("Child", root(queue.formatted("Queue", 10), queue.formatted("Added", 1))), failing("Child")),
                disableRollback);
        if (disableRollback) {
            stack.rollBack();
        }

        Map<String, String> nested = stack.resources(nestedStack());
        assertEquals(Set.of("Queue"), nested.keySet());
        assertEquals("5", sqs().getQueueAttributes(request -> request.queueUrl(nested.get("Queue"))
                .attributeNames(QueueAttributeName.DELAY_SECONDS)).attributes().get(QueueAttributeName.DELAY_SECONDS));
    }

    // Catches: a nested stack taken for one that goes back as its root did so before, so that an update of the nested
    // stack alone puts back the policy the bucket had before the one that failed.
    @Test
    void anUpdateOfANestedStackAloneAfterItsRootWentBackWritesWhatItsTemplateHas() {
        stack.create(root(nested("Child", template(policies("a s -")))));
        fail(root(nested("Child", template(policies("b s -"))), failing("Child")), true);
        stack.rollBack();
        assertEquals("s", policy());

        updateNestedStack(template(String.join(",", policies("b s -")), failing("Second")), "UPDATE_FAILED");
        assertEquals("b", policy());
        updateNestedStack(template(policies("a s -")), "UPDATE_COMPLETE");

        assertEquals("a", policy());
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
        String elsewhere = moved.replace("\"Bucket\": \"" + bucket() + "\"", "\"Bucket\": {\"Ref\": \"Other\"}")
                .replace("\"arn:aws:s3:::" + bucket() + "/*\"", "{\"Fn::Sub\": \"${Other.Arn}/*\"}");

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

    private static String root(String... resources) {
        return "{\"Resources\": {" + String.join(",", resources) + "}}";
    }

    /** A stack with this template. Each has a URL of its own, as the stack reads the one it goes back to again. */
    private String nested(String logicalId, String template) {
        String bucket = stack.name() + "-" + hosted.size();
        hosted.add(bucket);
        return """
                "%s": {"Type": "AWS::CloudFormation::Stack", "Properties": {"TemplateURL": "%s"}}""".formatted(
                logicalId, NestedTemplates.host(bucket, template));
    }

    private void fail(String template, boolean disableRollback) {
        if (disableRollback) {
            stack.updateWithoutRollback(template, "UPDATE_FAILED");
        } else {
            stack.update(template, "UPDATE_ROLLBACK_COMPLETE");
        }
    }

    /** The policies with the Sids of First, Second and New, each after the one before it, and none for a dash. */
    private String[] policies(String sids) {
        List<String> policies = new ArrayList<>();
        String before = "";
        for (String logicalId : List.of("First", "Second", "New")) {
            String sid = sids.split(" ")[List.of("First", "Second", "New").indexOf(logicalId)];
            if (!"-".equals(sid)) {
                policies.add(policy(logicalId, after(before), sid));
                before = logicalId;
            }
        }
        return policies.toArray(String[]::new);
    }

    /** A resource that fails after {@code logicalId}, as its bucket is missing. */
    private String failing(String logicalId) {
        return POLICY.formatted("Failing", after(logicalId), stack.name() + "-missing", "Failing");
    }

    private String nestedStack() {
        return stack.resources(stack.name()).get("Child");
    }

    private void updateNestedStack(String template, String expectedStatus) {
        CloudFormationClient client = stack.client(CloudFormationClient.builder());
        client.updateStack(request -> request.stackName(nestedStack()).templateBody(template).disableRollback(true));
        CfnStackWaits.awaitStatus(client, nestedStack(), expectedStatus);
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
