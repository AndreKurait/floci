package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An {@code AWS::SNS::TopicPolicy} whose {@code Topics} names a topic of another account: that topic is the other
 * account's, so its own policy decides beside the caller's, or the stack's role's, what the stack does to it when it
 * sets the policy, takes it off a topic the template drops, deletes it and undoes a failed update. Without the grant
 * of that account the stack leaves the topic as it is.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationTopicPolicyOfAnotherAccountIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String EVERYTHING = allow("cloudformation:*", "sns:*", "sqs:*");
    private static final String SET = "sns:SetTopicAttributes";

    private final String owner = "97" + account.substring(2);
    private SnsClient theirs;
    private SnsClient own;
    private String theirTopic;
    private String ownTopic;
    private String ownerOnly;
    private String ownBefore;

    @BeforeEach
    void bothAccountsHaveATopic() {
        theirs = AwsTestClients.create(SnsClient.builder(), owner, Region.US_EAST_1, baseUri);
        own = AwsTestClients.create(SnsClient.builder(), account, Region.US_EAST_1, baseUri);
        theirTopic = theirs.createTopic(request -> request.name("shared-" + suffix)).topicArn();
        ownTopic = own.createTopic(request -> request.name("mine-" + suffix)).topicArn();
        cleanup.register(() -> theirs.deleteTopic(request -> request.topicArn(theirTopic)));
        cleanup.register(() -> own.deleteTopic(request -> request.topicArn(ownTopic)));
        ownerOnly = document(owner, "Owner", "sns:*", theirTopic);
        theirs.setTopicAttributes(request -> request.topicArn(theirTopic).attributeName("Policy")
                .attributeValue(ownerOnly));
        ownBefore = policy(own, ownTopic);
    }

    @AfterEach
    void closeClients() {
        theirs.close();
        own.close();
    }

    @Test
    void withoutAGrantOfTheTopicNoTopicIsWritten() {
        assertCreateRefused(caller(EVERYTHING), template("first", true, ownTopic, theirTopic), SET, theirTopic);

        assertEquals(ownerOnly, policy(theirs, theirTopic));
        assertEquals(ownBefore, policy(own, ownTopic));
    }

    @Test
    void aGrantedStackWritesResetsAndDeletesThatTopicAlone() {
        Map<String, String> caller = caller(EVERYTHING);
        grant();
        deploy("CreateStack", caller, template("first", true, ownTopic, theirTopic), "CREATE_COMPLETE");
        assertThat(policy(theirs, theirTopic), containsString("first"));
        assertThat(policy(own, ownTopic), containsString("first"));

        deploy("UpdateStack", caller, template("second", true, ownTopic), "UPDATE_COMPLETE");
        assertThat(policy(theirs, theirTopic), not(containsString("first")));
        assertThat(policy(own, ownTopic), containsString("second"));

        deleteStack(caller);
        assertEquals(ownBefore, policy(own, ownTopic));
    }

    @Test
    void anUpdateThatAddsAnotherAccountsTopicIsRefused() {
        Map<String, String> caller = caller(EVERYTHING);
        deploy("CreateStack", caller, template("first", true, ownTopic), "CREATE_COMPLETE");

        deploy("UpdateStack", caller, template("second", true, ownTopic, theirTopic), "UPDATE_ROLLBACK_COMPLETE");

        assertRefused(theirTopic);
        assertEquals(ownerOnly, policy(theirs, theirTopic));
        assertThat(policy(own, ownTopic), containsString("first"));
    }

    @Test
    void anUpdateThatDropsAnotherAccountsTopicIsRefusedOnceTheGrantIsGone() {
        Map<String, String> caller = caller(EVERYTHING);
        grant();
        deploy("CreateStack", caller, template("first", true, ownTopic, theirTopic), "CREATE_COMPLETE");
        revoke();

        deploy("UpdateStack", caller, template("second", true, ownTopic), "UPDATE_ROLLBACK_COMPLETE");

        assertRefused(theirTopic);
        assertEquals(ownerOnly, policy(theirs, theirTopic));
        assertThat(policy(own, ownTopic), containsString("first"));
    }

    /** The owner deleted the topic the update drops: it has no policy to reset, so the update asks nothing for it. */
    @Test
    void anUpdateThatDropsATopicTheOwnerDeletedSucceeds() {
        Map<String, String> caller = caller(EVERYTHING);
        grant();
        deploy("CreateStack", caller, template("first", true, ownTopic, theirTopic), "CREATE_COMPLETE");
        theirs.deleteTopic(request -> request.topicArn(theirTopic));

        deploy("UpdateStack", caller, template("second", true, ownTopic), "UPDATE_COMPLETE");

        assertThat(policy(own, ownTopic), containsString("second"));
    }

    @Test
    void deletingTheStackIsRefusedOnceTheGrantIsGone() {
        Map<String, String> caller = caller(EVERYTHING);
        grant();
        deploy("CreateStack", caller, template("first", true, ownTopic, theirTopic), "CREATE_COMPLETE");
        revoke();

        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));

        assertThat(stackEvents(), containsString("is not authorized to perform: " + SET));
        assertThat(stackEvents(), containsString(theirTopic));
        assertEquals(ownerOnly, policy(theirs, theirTopic));
        assertThat(policy(own, ownTopic), containsString("first"));

        grant();
        deleteStack(caller);
        assertEquals(ownBefore, policy(own, ownTopic));
    }

    /** The owner deleted the topic and its policy with it: the stack asks for nothing and the policy counts as gone. */
    @Test
    void deletingTheStackAfterTheTopicsOwnerDeletedTheTopicSucceeds() {
        Map<String, String> caller = caller(EVERYTHING);
        grant();
        deploy("CreateStack", caller, template("first", true, ownTopic, theirTopic), "CREATE_COMPLETE");
        theirs.deleteTopic(request -> request.topicArn(theirTopic));

        deleteStack(caller);

        assertEquals(ownBefore, policy(own, ownTopic));
    }

    @Test
    void theStacksRoleNeedsTheRightToo() {
        grant();
        String granted = policy(theirs, theirTopic);

        createAs(caller(EVERYTHING, allow("iam:PassRole")), template("first", true, theirTopic),
                serviceRole("deployer", allow("sns:GetTopicAttributes")));

        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertRefused(theirTopic);
        assertEquals(granted, policy(theirs, theirTopic));
    }

    @Test
    void aFailedUpdateIsNotUndoneOnATopicWhoseGrantItsOwnWriteTookAway() {
        Map<String, String> caller = caller(EVERYTHING);
        grant();
        deploy("CreateStack", caller, template("first", true, theirTopic), "CREATE_COMPLETE");

        String withoutGrant = template("second", false, theirTopic);
        String failing = withoutGrant.substring(0, withoutGrant.length() - 2)
                + CfnStackWaits.failingResourceAfter("Resource") + "}}";
        deploy("UpdateStack", caller, failing, "UPDATE_ROLLBACK_FAILED");

        assertThat(stackEvents(), containsString("is not authorized to perform: " + SET));
        assertThat(policy(theirs, theirTopic), containsString("second"));
    }

    /** A queue URL names the owner's account, but SQS looks the queue up in the account that asks. */
    @Test
    void aQueuePolicyNeverReachesAnotherAccountsQueue() {
        try (SqsClient theirQueues = AwsTestClients.create(SqsClient.builder(), owner, Region.US_EAST_1, baseUri)) {
            String queueUrl = theirQueues.createQueue(request -> request.queueName("shared-" + suffix)).queueUrl();
            cleanup.register(() -> {
                try (SqsClient deleting = AwsTestClients.create(SqsClient.builder(), owner, Region.US_EAST_1,
                        baseUri)) {
                    deleting.deleteQueue(request -> request.queueUrl(queueUrl));
                }
            });
            String before = theirQueues.getQueueAttributes(request -> request.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.ALL)).attributes().toString();

            createAs(caller(EVERYTHING), resource("AWS::SQS::QueuePolicy", "\"Queues\":[\"" + queueUrl + "\"],"
                    + "\"PolicyDocument\":{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"stack\","
                    + "\"Effect\":\"Allow\",\"Principal\":\"*\",\"Action\":\"sqs:SendMessage\",\"Resource\":\"*\"}]}"),
                    null);
            terminal();

            assertEquals(before, theirQueues.getQueueAttributes(request -> request.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.ALL)).attributes().toString());
        }
    }

    private void assertRefused(String topic) {
        String reason = CfnStackWaits.failedResourceReason(stack, root.get("Authorization"));
        assertThat(reason, containsString("is not authorized to perform: " + SET));
        assertThat(reason, containsString(topic));
    }

    /** The owner lets the account of the stack set the policy of the topic. */
    private void grant() {
        theirs.setTopicAttributes(request -> request.topicArn(theirTopic).attributeName("Policy")
                .attributeValue(document(account, "Grant", SET, theirTopic)));
    }

    /** The owner takes the grant away, whatever the stack wrote since. */
    private void revoke() {
        theirs.setTopicAttributes(request -> request.topicArn(theirTopic).attributeName("Policy")
                .attributeValue(ownerOnly));
    }

    private static String policy(SnsClient client, String topic) {
        return client.getTopicAttributes(request -> request.topicArn(topic)).attributes().get("Policy");
    }

    private static String document(String principal, String sid, String action, String topic) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statement(principal, sid, action, topic) + "]}";
    }

    private static String statement(String principal, String sid, String action, String topic) {
        return "{\"Sid\":\"" + sid + "\",\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::" + principal
                + ":root\"},\"Action\":\"" + action + "\",\"Resource\":\"" + topic + "\"}";
    }

    /**
     * A topic policy of the topics, its document carrying {@code marker} and, with {@code keepsGrant}, the right of
     * the stack's account to set the policy again.
     */
    private String template(String marker, boolean keepsGrant, String... topics) {
        String statements = "{\"Sid\":\"" + marker + "\",\"Effect\":\"Allow\",\"Principal\":\"*\","
                + "\"Action\":\"sns:Publish\",\"Resource\":\"*\"}";
        if (keepsGrant) {
            statements += "," + statement(account, "Grant", "sns:SetTopicAttributes", "*");
        }
        return resource("AWS::SNS::TopicPolicy", "\"Topics\":[\"" + String.join("\",\"", topics) + "\"],"
                + "\"PolicyDocument\":{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
    }
}
