package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.testing.AllowingAuthorizers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A topic ARN of another account names that account's topic: GetTopicAttributes, SetTopicAttributes,
 * AddPermission, RemovePermission and DeleteTopic act on it, never on the caller's topic of the same name, and
 * answer NotFound, or for DeleteTopic nothing, when that account has no such topic. Whether the caller may is
 * decided before the service runs, against the topic's policy.
 */
class SnsForeignTopicArnTest {

    private static final String REGION = "us-east-1";
    private static final String CALLER = "000000000000";
    private static final String OWNER = "000000000002";
    private static final String NAME = "shared-name";
    private static final String CALLER_ARN = "arn:aws:sns:" + REGION + ":" + CALLER + ":" + NAME;
    private static final String OWNER_ARN = "arn:aws:sns:" + REGION + ":" + OWNER + ":" + NAME;

    private AccountAwareStorageBackend<Topic> topics;
    private AccountAwareStorageBackend<Subscription> subscriptions;
    private SnsService sns;

    @BeforeEach
    void setUp() {
        topics = AccountAwareStorageBackend.inMemory(CALLER);
        subscriptions = AccountAwareStorageBackend.inMemory(CALLER);
        sns = new SnsService(topics, subscriptions, new RegionResolver(REGION, CALLER), null, null, allowServiceCalls(),
                AllowingAuthorizers::allowQueueKeys);
        sns.createTopic(NAME, Map.of("DisplayName", "the caller's"), null, REGION);
    }

    @Test
    void getTopicAttributesReadsTheOwnersTopic() {
        ownerTopic();

        Map<String, String> attributes = sns.getTopicAttributes(OWNER_ARN, REGION);

        assertEquals(OWNER_ARN, attributes.get("TopicArn"));
        assertEquals("the owner's", attributes.get("DisplayName"));
        assertEquals(OWNER, attributes.get("Owner"));
        assertEquals("1", attributes.get("SubscriptionsConfirmed"));
        String policy = attributes.get("Policy");
        assertTrue(policy.contains("\"AWS:SourceOwner\":\"" + OWNER + "\""), policy);
    }

    @Test
    void setTopicAttributesChangesTheOwnersTopicOnly() {
        ownerTopic();

        sns.setTopicAttributes(OWNER_ARN, "DisplayName", "renamed", REGION);

        assertEquals("renamed", stored(OWNER, OWNER_ARN).getAttributes().get("DisplayName"));
        assertEquals("the caller's", stored(CALLER, CALLER_ARN).getAttributes().get("DisplayName"));
    }

    /** What a stack that failed does with an attribute the topic did not have before. */
    @Test
    void takingAnAttributeBackChangesTheOwnersTopicOnly() {
        ownerTopic();

        sns.removeTopicAttribute(OWNER_ARN, "DisplayName", REGION);

        assertFalse(stored(OWNER, OWNER_ARN).getAttributes().containsKey("DisplayName"));
        assertEquals("the caller's", stored(CALLER, CALLER_ARN).getAttributes().get("DisplayName"));
    }

    @Test
    void addPermissionGrantsOnTheOwnersTopicOnly() {
        ownerTopic();

        sns.addPermission(OWNER_ARN, "grant", List.of("111122223333"), List.of("Publish"), REGION);

        String policy = stored(OWNER, OWNER_ARN).getAttributes().get("Policy");
        assertTrue(policy.contains("\"Sid\":\"grant\""), policy);
        assertTrue(policy.contains("\"AWS:SourceOwner\":\"" + OWNER + "\""), policy);
        assertFalse(policyOf(CALLER, CALLER_ARN).contains("\"Sid\":\"grant\""));
    }

    @Test
    void removePermissionEditsTheOwnersTopicOnly() {
        ownerTopic();
        sns.addPermission(CALLER_ARN, "grant", List.of("111122223333"), List.of("Publish"), REGION);
        sns.addPermission(OWNER_ARN, "grant", List.of("111122223333"), List.of("Publish"), REGION);

        sns.removePermission(OWNER_ARN, "grant", REGION);

        assertFalse(stored(OWNER, OWNER_ARN).getAttributes().get("Policy").contains("\"Sid\":\"grant\""));
        assertTrue(stored(CALLER, CALLER_ARN).getAttributes().get("Policy").contains("\"Sid\":\"grant\""));
    }

    @Test
    void deleteTopicDeletesTheOwnersTopicAndItsSubscriptionsOnly() {
        ownerTopic();

        sns.deleteTopic(OWNER_ARN, REGION);

        assertTrue(topics.getForAccount(OWNER, key(OWNER_ARN)).isEmpty());
        assertTrue(subscriptions.getForAccount(OWNER, "sub::" + REGION + "::" + OWNER_ARN + ":sub-1").isEmpty());
        assertEquals("the caller's", stored(CALLER, CALLER_ARN).getAttributes().get("DisplayName"));
    }

    @Test
    void anOwnerWithoutTheTopicIsNotFoundAndTheCallersTopicIsUntouched() {
        assertNotFound(() -> sns.getTopicAttributes(OWNER_ARN, REGION));
        assertNotFound(() -> sns.setTopicAttributes(OWNER_ARN, "DisplayName", "renamed", REGION));
        assertNotFound(() -> sns.addPermission(OWNER_ARN, "grant", List.of("111122223333"), List.of("Publish"),
                REGION));
        assertNotFound(() -> sns.removePermission(OWNER_ARN, "grant", REGION));
        sns.deleteTopic(OWNER_ARN, REGION);

        assertEquals("the caller's", stored(CALLER, CALLER_ARN).getAttributes().get("DisplayName"));
        assertFalse(policyOf(CALLER, CALLER_ARN).contains("\"Sid\":\"grant\""));
        assertTrue(topics.getForAccount(OWNER, key(OWNER_ARN)).isEmpty());
    }

    /** The owner's topic of the caller's topic's name, with one confirmed subscription kept in the owner's account. */
    private void ownerTopic() {
        Topic topic = new Topic(NAME, OWNER_ARN);
        topic.getAttributes().put("DisplayName", "the owner's");
        topics.putForAccount(OWNER, key(OWNER_ARN), topic);
        Subscription subscription = new Subscription(OWNER_ARN + ":sub-1", OWNER_ARN, "sqs",
                "arn:aws:sqs:" + REGION + ":" + OWNER + ":queue", OWNER);
        subscriptions.putForAccount(OWNER, "sub::" + REGION + "::" + subscription.getSubscriptionArn(), subscription);
    }

    private Topic stored(String account, String arn) {
        return topics.getForAccount(account, key(arn)).orElseThrow();
    }

    private String policyOf(String account, String arn) {
        String policy = stored(account, arn).getAttributes().get("Policy");
        return policy == null ? "" : policy;
    }

    private static String key(String arn) {
        return "topic::" + REGION + "::" + arn;
    }

    private static void assertNotFound(Executable call) {
        AwsException e = assertThrows(AwsException.class, call);
        assertEquals("NotFound", e.getErrorCode(), e.getMessage());
    }
}
