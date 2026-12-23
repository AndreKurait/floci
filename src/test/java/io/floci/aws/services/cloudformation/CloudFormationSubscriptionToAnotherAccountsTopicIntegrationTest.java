package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.Subscription;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code AWS::SNS::Subscription} whose {@code TopicArn} names a topic of another account. Subscribing is a request
 * for that topic, so the topic's own policy decides beside the caller's, or the stack's role's, whether the stack
 * subscribes, with the protocol, endpoint and attributes the template gives. The subscription then belongs to the
 * stack's account: setting its attributes and removing it are decided by the policies of that account, as a direct
 * request decides them. Without the grant the stack makes no subscription and leaves the topic as it is.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationSubscriptionToAnotherAccountsTopicIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String SUBSCRIBE = "sns:Subscribe";
    private static final String SET_ATTRIBUTES = "sns:SetSubscriptionAttributes";
    private static final String UNSUBSCRIBE = "sns:Unsubscribe";
    private static final String EVERYTHING = allow("cloudformation:*", "sns:*", "sqs:*");
    private static final String WITHOUT_UNSUBSCRIBE = allow("cloudformation:*", "sqs:*", SUBSCRIBE, SET_ATTRIBUTES);
    private static final String WITHOUT_SETTING = allow("cloudformation:*", "sqs:*", SUBSCRIBE, UNSUBSCRIBE);
    private static final String WITHOUT_SUBSCRIBE = allow("cloudformation:*", "sqs:*", SET_ATTRIBUTES, UNSUBSCRIBE);

    private final String owner = "97" + account.substring(2);
    private final String deployer = "deployer-" + suffix;
    private SnsClient theirs;
    private SnsClient own;
    private SqsClient queues;
    private String theirTopic;
    private String ownTopic;
    private String ownerOnly;
    private String firstQueue;
    private String secondQueue;

    @BeforeEach
    void bothAccountsHaveATopicAndTheStacksAccountHasQueues() {
        theirs = AwsTestClients.create(SnsClient.builder(), owner, Region.US_EAST_1, baseUri);
        own = AwsTestClients.create(SnsClient.builder(), account, Region.US_EAST_1, baseUri);
        queues = AwsTestClients.create(SqsClient.builder(), account, Region.US_EAST_1, baseUri);
        theirTopic = theirs.createTopic(request -> request.name("shared-" + suffix)).topicArn();
        ownTopic = own.createTopic(request -> request.name("mine-" + suffix)).topicArn();
        cleanup.register(() -> theirs.deleteTopic(request -> request.topicArn(theirTopic)));
        cleanup.register(() -> own.deleteTopic(request -> request.topicArn(ownTopic)));
        firstQueue = queue("first");
        secondQueue = queue("second");
        ownerOnly = document(owner, "Owner", "\"sns:*\"", "");
        setPolicy(ownerOnly);
    }

    @AfterEach
    void closeClients() {
        theirs.close();
        own.close();
        queues.close();
    }

    @Test
    void withoutAGrantOfTheTopicNoSubscriptionIsMade() {
        assertCreateRefused(caller(EVERYTHING), template(theirTopic, firstQueue, ""), SUBSCRIBE, theirTopic);

        assertEquals(List.of(), subscriptions(theirs, theirTopic));
    }

    @Test
    void aGrantOfTheTopicIsNotEnoughWithoutTheCallersOwnRightToSubscribe() {
        grant(SUBSCRIBE);

        assertCreateRefused(caller(WITHOUT_SUBSCRIBE), template(theirTopic, firstQueue, ""), SUBSCRIBE, theirTopic);

        assertEquals(List.of(), subscriptions(theirs, theirTopic));
    }

    /** Only the grant to subscribe is the topic's to give: the subscription is the stack's account's own. */
    @Test
    void aGrantedStackSubscribesAndRemovesTheSubscription() {
        Map<String, String> caller = caller(EVERYTHING);
        grant(SUBSCRIBE);

        deploy("CreateStack", caller, template(theirTopic, firstQueue, ""), "CREATE_COMPLETE");
        assertEquals(List.of(firstQueue), subscriptions(theirs, theirTopic));

        deleteStack(caller);
        assertEquals(List.of(), subscriptions(theirs, theirTopic));
    }

    @Test
    void aTopicOfTheStacksOwnAccountNeedsNoGrant() {
        Map<String, String> caller = caller(EVERYTHING);

        deploy("CreateStack", caller, template(ownTopic, firstQueue, ""), "CREATE_COMPLETE");
        assertEquals(List.of(firstQueue), subscriptions(own, ownTopic));

        deleteStack(caller);
        assertEquals(List.of(), subscriptions(own, ownTopic));
    }

    /** The request carries the protocol and the endpoint, which a condition of the topic's policy reads. */
    @Test
    void aConditionOfTheTopicsPolicyOnTheEndpointDecidesTheSubscription() {
        Map<String, String> caller = caller(EVERYTHING);
        setPolicy(document(account, "Grant", "[\"" + SUBSCRIBE + "\"]", ",\"Condition\":{\"StringEquals\":"
                + "{\"sns:Endpoint\":\"" + firstQueue + "\",\"sns:Protocol\":\"sqs\"}}"));

        assertCreateRefused(caller, template(theirTopic, secondQueue, ""), SUBSCRIBE, theirTopic);

        assertEquals(List.of(), subscriptions(theirs, theirTopic));
    }

    @Test
    void aConditionOfTheTopicsPolicyAllowsTheSubscriptionItNames() {
        Map<String, String> caller = caller(EVERYTHING);
        setPolicy(document(account, "Grant", "[\"" + SUBSCRIBE + "\"]", ",\"Condition\":{\"StringEquals\":"
                + "{\"sns:Endpoint\":\"" + firstQueue + "\",\"sns:Protocol\":\"sqs\"}}"));

        deploy("CreateStack", caller, template(theirTopic, firstQueue, ""), "CREATE_COMPLETE");

        assertEquals(List.of(firstQueue), subscriptions(theirs, theirTopic));
    }

    @Test
    void aReplacementIsRefusedOnceTheGrantIsGoneAndKeepsTheSubscription() {
        Map<String, String> caller = caller(EVERYTHING);
        grant(SUBSCRIBE);
        deploy("CreateStack", caller, template(theirTopic, firstQueue, ""), "CREATE_COMPLETE");
        revoke();

        deploy("UpdateStack", caller, template(theirTopic, secondQueue, ""), "UPDATE_ROLLBACK_COMPLETE");

        assertRefused(SUBSCRIBE);
        assertEquals(List.of(firstQueue), subscriptions(theirs, theirTopic));
    }

    @Test
    void aReplacementRemovesTheOldSubscriptionOnlyWhereTheCallerMayRemoveIt() {
        Map<String, String> caller = user(deployer, WITHOUT_UNSUBSCRIBE);
        grant(SUBSCRIBE);
        deploy("CreateStack", caller, template(theirTopic, firstQueue, ""), "CREATE_COMPLETE");

        send("UpdateStack", caller, template(theirTopic, secondQueue, ""), null);
        CfnStackWaits.awaitTerminal(stack, root.get("Authorization"));

        assertThat(stackEvents(), containsString("is not authorized to perform: " + UNSUBSCRIBE));
        assertTrue(subscriptions(theirs, theirTopic).contains(firstQueue), "the old subscription is still there");
    }

    // Catches: the stack removed the subscription of a resource that got another logical ID, and needed the right to.
    @Test
    void aSubscriptionThatOnlyGetsAnotherLogicalIdStaysAndNeedsNoRightToRemoveIt() {
        Map<String, String> caller = user(deployer, WITHOUT_UNSUBSCRIBE);
        grant(SUBSCRIBE);
        String template = template(theirTopic, firstQueue, "");
        deploy("CreateStack", caller, template, "CREATE_COMPLETE");

        deploy("UpdateStack", caller, template.replace("\"Resource\":{\"Type\"", "\"Renamed\":{\"Type\""),
                "UPDATE_COMPLETE");

        assertThat(stackEvents(), not(containsString("is not authorized to perform")));
        assertEquals(List.of(firstQueue), subscriptions(theirs, theirTopic));
    }

    @Test
    void anUpdateThatSetsAttributesIsRefusedWithoutTheRightToSetThem() {
        Map<String, String> caller = user(deployer, WITHOUT_SETTING);
        grant(SUBSCRIBE);
        deploy("CreateStack", caller, template(theirTopic, firstQueue, ",\"RawMessageDelivery\":false"),
                "CREATE_COMPLETE");

        deploy("UpdateStack", caller, template(theirTopic, firstQueue, ",\"RawMessageDelivery\":true"),
                "UPDATE_ROLLBACK_COMPLETE");

        assertRefused(SET_ATTRIBUTES);
        assertEquals("false", rawMessageDelivery());

        callerMay(EVERYTHING);
        deploy("UpdateStack", caller, template(theirTopic, firstQueue, ",\"RawMessageDelivery\":true"),
                "UPDATE_COMPLETE");
        assertEquals("true", rawMessageDelivery());
    }

    @Test
    void deletingTheStackIsRefusedWithoutTheRightToRemoveTheSubscription() {
        Map<String, String> caller = user(deployer, EVERYTHING);
        grant(SUBSCRIBE);
        deploy("CreateStack", caller, template(theirTopic, firstQueue, ""), "CREATE_COMPLETE");
        callerMay(WITHOUT_UNSUBSCRIBE);

        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));

        assertThat(stackEvents(), containsString("is not authorized to perform: " + UNSUBSCRIBE));
        assertEquals(List.of(firstQueue), subscriptions(theirs, theirTopic));

        callerMay(EVERYTHING);
        deleteStack(caller);
        assertEquals(List.of(), subscriptions(theirs, theirTopic));
    }

    /** The owner deleted the topic and the subscriptions with it: removing the stack's one asks for nothing. */
    @Test
    void deletingTheStackAfterTheTopicsOwnerDeletedTheTopicSucceeds() {
        Map<String, String> caller = user(deployer, EVERYTHING);
        grant(SUBSCRIBE);
        deploy("CreateStack", caller, template(theirTopic, firstQueue, ""), "CREATE_COMPLETE");
        theirs.deleteTopic(request -> request.topicArn(theirTopic));

        deleteStack(caller);
    }

    @Test
    void aFailedCreateIsUndoneOnlyWhereTheCallerMayRemoveTheSubscription() {
        Map<String, String> caller = user(deployer, WITHOUT_UNSUBSCRIBE);
        grant(SUBSCRIBE);
        String template = template(theirTopic, firstQueue, "");
        String failing = template.substring(0, template.length() - 2)
                + CfnStackWaits.failingResourceAfter("Resource") + "}}";

        deploy("CreateStack", caller, failing, "ROLLBACK_FAILED");

        assertThat(stackEvents(), containsString("is not authorized to perform: " + UNSUBSCRIBE));
        assertEquals(List.of(firstQueue), subscriptions(theirs, theirTopic));

        callerMay(EVERYTHING);
        deleteStack(caller);
        assertEquals(List.of(), subscriptions(theirs, theirTopic));
    }

    @Test
    void theStacksRoleNeedsTheRightToo() {
        grant(SUBSCRIBE);

        createAs(caller(EVERYTHING, allow("iam:PassRole")), template(theirTopic, firstQueue, ""),
                serviceRole("deployer", allow("sqs:GetQueueAttributes")));

        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertRefused(SUBSCRIBE);
        assertEquals(List.of(), subscriptions(theirs, theirTopic));
    }

    private String queue(String name) {
        String url = queues.createQueue(request -> request.queueName(name + "-" + suffix)).queueUrl();
        cleanup.register(() -> queues.deleteQueue(request -> request.queueUrl(url)));
        return queues.getQueueAttributes(request -> request.queueUrl(url).attributeNames(QueueAttributeName.QUEUE_ARN))
                .attributes().get(QueueAttributeName.QUEUE_ARN);
    }

    /** The endpoints the topic's subscriptions deliver to. */
    private static List<String> subscriptions(SnsClient client, String topic) {
        return client.listSubscriptionsByTopic(request -> request.topicArn(topic)).subscriptions().stream()
                .map(Subscription::endpoint).collect(Collectors.toList());
    }

    private String rawMessageDelivery() {
        String arn = theirs.listSubscriptionsByTopic(request -> request.topicArn(theirTopic)).subscriptions().get(0)
                .subscriptionArn();
        return theirs.getSubscriptionAttributes(request -> request.subscriptionArn(arn)).attributes()
                .get("RawMessageDelivery");
    }

    private void assertRefused(String action) {
        String reason = CfnStackWaits.failedResourceReason(stack, root.get("Authorization"));
        assertThat(reason, containsString("is not authorized to perform: " + action));
        assertThat(reason, containsString(theirTopic));
    }

    /** Every event of the stack, delete and rollback failures included. */
    private String stackEvents() {
        return CfnRequests.cfn("DescribeStackEvents", stack).headers(root).when().post("/").then().statusCode(200)
                .extract().asString();
    }

    /** The account of the stack changes what its {@link #deployer} may do to {@code statements}. */
    private void callerMay(String... statements) {
        EnforcementFixtures.putUserPolicy(port(), auth(account, "iam"), deployer, "inline",
                policyOf(String.join(",", statements)));
    }

    /** The owner lets the account of the stack do {@code actions} on the topic. */
    private void grant(String... actions) {
        String listed = Arrays.stream(actions).map(action -> "\"" + action + "\"")
                .collect(Collectors.joining(","));
        setPolicy(document(account, "Grant", "[" + listed + "]", ""));
    }

    /** The owner takes the grant away. */
    private void revoke() {
        setPolicy(ownerOnly);
    }

    private void setPolicy(String document) {
        theirs.setTopicAttributes(request -> request.topicArn(theirTopic).attributeName("Policy")
                .attributeValue(document));
    }

    /** A policy for the topic, allowing the root of {@code principal} {@code actions} where {@code more} says. */
    private String document(String principal, String sid, String actions, String more) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"" + sid + "\",\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"arn:aws:iam::" + principal + ":root\"},\"Action\":" + actions
                + ",\"Resource\":\"" + theirTopic + "\"" + more + "}]}";
    }

    /** A subscription of {@code topic} delivering to {@code endpoint}, with {@code more} properties. */
    private static String template(String topic, String endpoint, String more) {
        return resource("AWS::SNS::Subscription", "\"TopicArn\":\"" + topic + "\",\"Protocol\":\"sqs\","
                + "\"Endpoint\":\"" + endpoint + "\"" + more);
    }
}
