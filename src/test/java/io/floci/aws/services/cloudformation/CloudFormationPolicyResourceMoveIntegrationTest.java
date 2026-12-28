package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A stack update that moves a topic, a queue, a bucket and a role's inline policy from one policy resource to a new one
 * writes the new policy first and deletes the old resource after. The delete must leave what the new resource wrote, a
 * Deny included, and a policy resource that is simply removed must still take its own policy off.
 */
@QuarkusTest
class CloudFormationPolicyResourceMoveIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {
              "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "%1$s-t"}},
              "Queue": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "%1$s-q"}},
              "Bucket": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%1$s-b"}},
              "Role": {"Type": "AWS::IAM::Role", "Properties": {"RoleName": "%1$s-r",
                "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{
                  "Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"},
                  "Action": "sts:AssumeRole"}]}}}%2$s
            },
            "Outputs": {
              "TopicArn": {"Value": {"Ref": "Topic"}},
              "QueueUrl": {"Value": {"Ref": "Queue"}}
            }}""";

    private static final String POLICIES = """
            ,
              "%1$sTopicPolicy": {"Type": "AWS::SNS::TopicPolicy", "Properties": {
                "Topics": [{"Ref": "Topic"}],
                "PolicyDocument": {"Version": "2012-10-17", "Statement": [{
                  "Sid": "%2$s", "Effect": "%3$s", "Principal": {"AWS": "*"},
                  "Action": "sns:Publish", "Resource": {"Ref": "Topic"}}]}}},
              "%1$sQueuePolicy": {"Type": "AWS::SQS::QueuePolicy", "Properties": {
                "Queues": [{"Ref": "Queue"}],
                "PolicyDocument": {"Version": "2012-10-17", "Statement": [{
                  "Sid": "%2$s", "Effect": "%3$s", "Principal": "*",
                  "Action": "sqs:SendMessage", "Resource": {"Fn::GetAtt": ["Queue", "Arn"]}}]}}},
              "%1$sBucketPolicy": {"Type": "AWS::S3::BucketPolicy", "Properties": {
                "Bucket": {"Ref": "Bucket"},
                "PolicyDocument": {"Version": "2012-10-17", "Statement": [{
                  "Sid": "%2$s", "Effect": "%3$s", "Principal": {"AWS": "arn:aws:iam::000000000000:root"},
                  "Action": "s3:GetObject", "Resource": "arn:aws:s3:::%4$s-b/*"}]}}},
              "%1$sRolePolicy": {"Type": "AWS::IAM::Policy", "Properties": {
                "PolicyName": "shared",
                "Roles": [{"Ref": "Role"}],
                "PolicyDocument": {"Version": "2012-10-17", "Statement": [{
                  "Sid": "%2$s", "Effect": "%3$s", "Action": "s3:GetObject", "Resource": "*"}]}}}""";

    /** The inline policy types, which put the same policy on the same targets as the types above. */
    private static final String INLINE_POLICIES = """
            ,
              "%1$sTopicInline": {"Type": "AWS::SNS::TopicInlinePolicy", "Properties": {
                "TopicArn": {"Ref": "Topic"},
                "PolicyDocument": {"Version": "2012-10-17", "Statement": [{
                  "Sid": "%2$s", "Effect": "%3$s", "Principal": {"AWS": "*"},
                  "Action": "sns:Publish", "Resource": {"Ref": "Topic"}}]}}},
              "%1$sQueueInline": {"Type": "AWS::SQS::QueueInlinePolicy", "Properties": {
                "Queue": {"Ref": "Queue"},
                "PolicyDocument": {"Version": "2012-10-17", "Statement": [{
                  "Sid": "%2$s", "Effect": "%3$s", "Principal": "*",
                  "Action": "sqs:SendMessage", "Resource": {"Fn::GetAtt": ["Queue", "Arn"]}}]}}},
              "%1$sRoleInline": {"Type": "AWS::IAM::RolePolicy", "Properties": {
                "PolicyName": "shared",
                "RoleName": {"Ref": "Role"},
                "PolicyDocument": {"Version": "2012-10-17", "Statement": [{
                  "Sid": "%2$s", "Effect": "%3$s", "Action": "s3:GetObject", "Resource": "*"}]}}}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-policy-move");

    @Test
    void movingATargetFromAnInlinePolicyResourceToAPolicyResourceKeepsTheNewPolicy() {
        Stack created = stack.create(inlineTemplate("Old", "AllowOld", "Allow"));
        String topicArn = output(created, "TopicArn");
        String queueUrl = output(created, "QueueUrl");
        assertTrue(topicPolicy(topicArn).contains("AllowOld"), topicPolicy(topicArn));
        assertTrue(queuePolicy(queueUrl).contains("AllowOld"), queuePolicy(queueUrl));
        assertTrue(rolePolicy().contains("AllowOld"), rolePolicy());

        stack.update(template("New", "DenyNew", "Deny"), "UPDATE_COMPLETE");

        // Catches: an inline policy resource that kept no claim, so that the delete of the old resource, after the
        // new one had written its policy to the same topic, queue and role, took that policy off again.
        for (String policy : new String[] {topicPolicy(topicArn), queuePolicy(queueUrl), rolePolicy()}) {
            assertTrue(policy.contains("DenyNew"), policy);
            assertFalse(policy.contains("AllowOld"), policy);
        }
    }

    @Test
    void removingAnInlinePolicyResourceTakesItsPolicyOffItsTargets() {
        Stack created = stack.create(inlineTemplate("Old", "AllowOld", "Allow"));
        String topicArn = output(created, "TopicArn");
        String queueUrl = output(created, "QueueUrl");

        stack.update(template(null, null, null), "UPDATE_COMPLETE");

        assertFalse(topicPolicy(topicArn).contains("AllowOld"), topicPolicy(topicArn));
        assertEquals("", queuePolicy(queueUrl));
        assertThrows(NoSuchEntityException.class, () -> rolePolicy());
    }

    // Catches: the replaced policy, whose former bucket is cleared as the update ends, taking off the policy another
    // resource wrote to that bucket in the same update, or that resource refused for the policy that is leaving.
    @Test
    void anotherResourceTakesTheBucketOfAReplacedBucketPolicy() {
        String bucketOne = stack.name() + "-b1";
        String bucketTwo = stack.name() + "-b2";
        stack.create(twoBuckets(bucketPolicyResource("Policy", "BucketOne", bucketOne, "AllowOld", "Allow")));
        assertTrue(bucketPolicy(bucketOne).contains("AllowOld"), bucketPolicy(bucketOne));

        stack.update(twoBuckets(bucketPolicyResource("Policy", "BucketTwo", bucketTwo, "AllowMoved", "Allow")
                + bucketPolicyResource("Taker", "BucketOne", bucketOne, "DenyNew", "Deny")), "UPDATE_COMPLETE");

        assertTrue(bucketPolicy(bucketOne).contains("DenyNew"), bucketPolicy(bucketOne));
        assertFalse(bucketPolicy(bucketOne).contains("AllowOld"), bucketPolicy(bucketOne));
        assertTrue(bucketPolicy(bucketTwo).contains("AllowMoved"), bucketPolicy(bucketTwo));

        // The replaced policy has no claim to its former bucket any more.
        stack.update(twoBuckets(bucketPolicyResource("Taker", "BucketOne", bucketOne, "DenyNew", "Deny")),
                "UPDATE_COMPLETE");

        assertTrue(bucketPolicy(bucketOne).contains("DenyNew"), bucketPolicy(bucketOne));
        assertEquals(404, assertThrows(S3Exception.class, () -> bucketPolicy(bucketTwo)).statusCode());
    }

    private String twoBuckets(String policies) {
        return """
                {"Resources": {
                  "BucketOne": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%1$s-b1"}},
                  "BucketTwo": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%1$s-b2"}}%2$s
                }}""".formatted(stack.name(), policies);
    }

    private static String bucketPolicyResource(String logicalId, String bucketLogicalId, String bucket, String sid,
                                               String effect) {
        return """
                ,
                  "%1$s": {"Type": "AWS::S3::BucketPolicy", "Properties": {
                    "Bucket": {"Ref": "%2$s"},
                    "PolicyDocument": {"Version": "2012-10-17", "Statement": [{
                      "Sid": "%4$s", "Effect": "%5$s",
                      "Principal": {"AWS": "arn:aws:iam::000000000000:root"},
                      "Action": "s3:GetObject", "Resource": "arn:aws:s3:::%3$s/*"}]}}}"""
                .formatted(logicalId, bucketLogicalId, bucket, sid, effect);
    }

    private String inlineTemplate(String policyName, String sid, String effect) {
        return TEMPLATE.formatted(stack.name(), INLINE_POLICIES.formatted(policyName, sid, effect));
    }

    @Test
    void movingATargetToANewPolicyResourceKeepsTheNewPolicy() {
        Stack created = stack.create(template("Old", "AllowOld", "Allow"));
        String topicArn = output(created, "TopicArn");
        String queueUrl = output(created, "QueueUrl");
        String bucket = stack.name() + "-b";
        assertTrue(topicPolicy(topicArn).contains("AllowOld"), topicPolicy(topicArn));
        assertTrue(queuePolicy(queueUrl).contains("AllowOld"), queuePolicy(queueUrl));
        assertTrue(bucketPolicy(bucket).contains("AllowOld"), bucketPolicy(bucket));
        assertTrue(rolePolicy().contains("AllowOld"), rolePolicy());

        stack.update(template("New", "DenyNew", "Deny"), "UPDATE_COMPLETE");

        // Catches: deleting the old policy resource after the new one wrote its policy took that policy off
        // again, so the Deny the update added was gone from the topic, the queue, the bucket and the role.
        for (String policy : new String[] {topicPolicy(topicArn), queuePolicy(queueUrl), bucketPolicy(bucket),
                rolePolicy()}) {
            assertTrue(policy.contains("DenyNew"), policy);
            assertFalse(policy.contains("AllowOld"), policy);
        }
    }

    @Test
    void removingAPolicyResourceTakesItsPolicyOffItsTargets() {
        Stack created = stack.create(template("Old", "AllowOld", "Allow"));
        String topicArn = output(created, "TopicArn");
        String queueUrl = output(created, "QueueUrl");
        String bucket = stack.name() + "-b";

        stack.update(template(null, null, null), "UPDATE_COMPLETE");

        // Catches: the guard that spares a policy another resource wrote also sparing the one the removed
        // resource wrote itself, which would leave its policy on the topic, the queue and the bucket.
        assertFalse(topicPolicy(topicArn).contains("AllowOld"), topicPolicy(topicArn));
        assertEquals("", queuePolicy(queueUrl));
        S3Exception noPolicy = assertThrows(S3Exception.class, () -> bucketPolicy(bucket));
        assertEquals(404, noPolicy.statusCode());
        assertThrows(NoSuchEntityException.class, () -> rolePolicy());
    }

    @Test
    void removingAPolicyResourceTakesOffAPolicyThatWasEditedMeanwhile() {
        Stack created = stack.create(template("Old", "AllowOld", "Allow"));
        String topicArn = output(created, "TopicArn");
        String queueUrl = output(created, "QueueUrl");
        String bucket = stack.name() + "-b";
        // AddPermission and PutBucketPolicy rewrite the whole policy, PutRolePolicy replaces the document.
        stack.client(SnsClient.builder()).addPermission(request -> request.topicArn(topicArn).label("AddedByHand")
                .awsAccountIds("000000000000").actionNames("Publish"));
        stack.client(SqsClient.builder()).addPermission(request -> request.queueUrl(queueUrl).label("AddedByHand")
                .awsAccountIds("000000000000").actions("SendMessage"));
        stack.client(S3Client.builder()).putBucketPolicy(request -> request.bucket(bucket).policy("""
                {"Version": "2012-10-17", "Statement": [{"Sid": "AddedByHand", "Effect": "Allow",
                  "Principal": {"AWS": "arn:aws:iam::000000000000:root"}, "Action": "s3:GetObject",
                  "Resource": "arn:aws:s3:::%s/*"}]}""".formatted(bucket)));
        stack.client(IamClient.builder()).putRolePolicy(request -> request.roleName(stack.name() + "-r")
                .policyName("shared").policyDocument("""
                        {"Version": "2012-10-17", "Statement": [{"Sid": "AddedByHand", "Effect": "Allow",
                          "Action": "s3:GetObject", "Resource": "*"}]}"""));

        stack.update(template(null, null, null), "UPDATE_COMPLETE");

        // Catches: a removed policy resource leaving the policy it wrote, as somebody else's rewrite of it, on a
        // topic, queue, bucket and role the stack no longer holds a policy resource for.
        assertFalse(topicPolicy(topicArn).contains("AddedByHand"), topicPolicy(topicArn));
        assertEquals("", queuePolicy(queueUrl));
        S3Exception noPolicy = assertThrows(S3Exception.class, () -> bucketPolicy(bucket));
        assertEquals(404, noPolicy.statusCode());
        assertThrows(NoSuchEntityException.class, () -> rolePolicy());
    }

    @Test
    void anUpdateThatDropsARoleTakesItsPolicyOffAlthoughAPutRolePolicyReplacedIt() {
        stack.create(twoRoles("[{\"Ref\": \"RoleA\"}, {\"Ref\": \"RoleB\"}]"));
        IamClient iam = stack.client(IamClient.builder());
        iam.putRolePolicy(request -> request.roleName(stack.name() + "-rb").policyName("shared").policyDocument("""
                {"Version": "2012-10-17", "Statement": [{"Sid": "AddedByHand", "Effect": "Allow",
                  "Action": "s3:GetObject", "Resource": "*"}]}"""));

        stack.update(twoRoles("[{\"Ref\": \"RoleA\"}]"), "UPDATE_COMPLETE");

        // Catches: an update that drops a role leaving the policy on it, because the document there is no longer
        // the one the resource wrote, so the role keeps permissions the stack does not own.
        assertThrows(NoSuchEntityException.class,
                () -> iam.getRolePolicy(request -> request.roleName(stack.name() + "-rb").policyName("shared")));
        assertTrue(iam.getRolePolicy(request -> request.roleName(stack.name() + "-ra").policyName("shared"))
                .policyDocument().contains("AllowAll"));
    }

    private String twoRoles(String roles) {
        return """
                {"Resources": {
                  "RoleA": {"Type": "AWS::IAM::Role", "Properties": {"RoleName": "%1$s-ra",
                    "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{
                      "Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"},
                      "Action": "sts:AssumeRole"}]}}},
                  "RoleB": {"Type": "AWS::IAM::Role", "Properties": {"RoleName": "%1$s-rb",
                    "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{
                      "Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"},
                      "Action": "sts:AssumeRole"}]}}},
                  "Policy": {"Type": "AWS::IAM::Policy", "Properties": {
                    "PolicyName": "shared", "Roles": %2$s,
                    "PolicyDocument": {"Version": "2012-10-17", "Statement": [{
                      "Sid": "AllowAll", "Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"}]}}}
                }}""".formatted(stack.name(), roles);
    }

    private String template(String policyName, String sid, String effect) {
        String policies = policyName == null ? "" : POLICIES.formatted(policyName, sid, effect, stack.name());
        return TEMPLATE.formatted(stack.name(), policies);
    }

    private static String output(Stack created, String key) {
        for (Output output : created.outputs()) {
            if (key.equals(output.outputKey())) {
                return output.outputValue();
            }
        }
        throw new AssertionError("No output " + key + " on " + created.stackName());
    }

    private String topicPolicy(String topicArn) {
        return stack.client(SnsClient.builder())
                .getTopicAttributes(request -> request.topicArn(topicArn)).attributes().get("Policy");
    }

    private String queuePolicy(String queueUrl) {
        return stack.client(SqsClient.builder())
                .getQueueAttributes(request -> request.queueUrl(queueUrl).attributeNames(QueueAttributeName.POLICY))
                .attributesAsStrings().getOrDefault("Policy", "");
    }

    private String bucketPolicy(String bucket) {
        return stack.client(S3Client.builder()).getBucketPolicy(request -> request.bucket(bucket)).policy();
    }

    /** The document of the stack's role's inline policy, URL-encoded as IAM answers it. */
    private String rolePolicy() {
        return stack.client(IamClient.builder())
                .getRolePolicy(request -> request.roleName(stack.name() + "-r").policyName("shared"))
                .policyDocument();
    }
}
