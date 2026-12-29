package io.floci.aws.testing;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.Target;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NotificationConfiguration;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a service that delivers to an encrypted queue or topic for the account, S3 for a bucket's events and
 * EventBridge for a rule's target, needs on its key. The service has no policies of its own: AWS decides it by the
 * key's policy naming the service principal (the "Configuring AWS KMS permissions" sections of the guides of Amazon
 * SQS and Amazon SNS, with {@code kms:GenerateDataKey} and {@code kms:Decrypt}), or for an EventBridge target that
 * names a role by the role's.
 */
public abstract class ServiceDeliveryKeyContract {

    protected static final String BOTH = "[\"kms:GenerateDataKey*\",\"kms:Decrypt\"]";

    @RegisterExtension
    protected final TestAccount account = new TestAccount();

    protected final KmsClient kms = account.client(KmsClient.builder());
    protected final SqsClient sqs = account.client(SqsClient.builder());
    protected final SnsClient sns = account.client(SnsClient.builder());
    private final EventBridgeClient events = account.client(EventBridgeClient.builder());
    private final S3Client s3 = account.client(S3Client.builder().forcePathStyle(true));

    /** The rule, and the source of the events it matches. */
    private final String rule = "rule-" + UUID.randomUUID();
    private final String ruleArn = "arn:aws:events:us-east-1:" + account.id() + ":rule/" + rule;
    private final String bucket = "bucket-" + UUID.randomUUID();
    protected final String bucketArn = "arn:aws:s3:::" + bucket;
    protected String key;

    /** A queue or topic, and the queue that shows what it was sent. */
    public record Destination(String arn, String queue) {
    }

    /** A new queue or topic encrypted with {@code key}. */
    protected abstract Destination destination(String key);

    /** The action that delivers to it. */
    protected abstract String action();

    /** Gives it {@code policy} as its resource policy. */
    protected abstract void setPolicy(Destination destination, String policy);

    /** Why {@code service} may not use the key of {@code destination} for {@code source}. */
    protected abstract Optional<String> refusal(String service, Destination destination, String source);

    /** Another service that delivers to it. */
    protected abstract String otherService();

    /** The configuration of a bucket that sends {@code event} to it. */
    protected abstract NotificationConfiguration notification(Destination destination, String event);

    @BeforeEach
    void createKey() {
        key = kms.createKey().keyMetadata().arn();
    }

    @Test
    void aServiceNeedsTheKeysPolicyToNameItWithBothActions() {
        Destination to = destination(key);
        assertThat(refusal("s3", to, bucketArn).orElse(""), containsString(key));

        keyPolicy(service("s3", "\"kms:GenerateDataKey\"", null));
        assertThat(refusal("s3", to, bucketArn).orElse(""), containsString("kms:Decrypt"));

        keyPolicy(service("s3", BOTH, bucketArn));
        assertEquals(Optional.empty(), refusal("s3", to, bucketArn));
        assertThat(refusal("s3", to, bucketArn + "-other").isPresent(), is(true));
        assertThat(refusal("events", to, bucketArn).isPresent(), is(true));
        assertThat(refusal(otherService(), to, bucketArn).isPresent(), is(true));

        keyPolicy(service(otherService(), BOTH, null));
        assertEquals(Optional.empty(), refusal(otherService(), to, bucketArn));
        assertThat(refusal("s3", to, bucketArn).isPresent(), is(true));
    }

    @Test
    void aServiceIsRefusedWhileTheKeyIsNotEnabled() {
        Destination to = destination(key);
        keyPolicy(service("s3", BOTH, bucketArn));
        assertEquals(Optional.empty(), refusal("s3", to, bucketArn));

        kms.disableKey(request -> request.keyId(key));
        assertThat(refusal("s3", to, bucketArn).orElse(""), containsString("is disabled"));

        kms.enableKey(request -> request.keyId(key));
        assertEquals(Optional.empty(), refusal("s3", to, bucketArn));
    }

    @Test
    void aBucketNotificationNeedsTheKeysPolicyToNameS3() {
        Destination to = destination(key);
        s3.createBucket(request -> request.bucket(bucket));
        letDeliver(to, "s3", bucketArn);
        NotificationConfiguration notification = notification(to, "s3:ObjectCreated:*");
        assertThat(assertAwsError("InvalidArgument", 400, () -> notifyOf(notification)).getMessage(),
                containsString("destination"));

        keyPolicy(service("s3", BOTH, bucketArn));
        notifyOf(notification);
        assertDelivered(to, "s3:TestEvent");
        put("first");
        assertDelivered(to, "first");

        // The configuration the bucket already holds stops reaching the destination once its key doesn't name S3.
        keyPolicy();
        put("revoked");
        keyPolicy(service("s3", BOTH, bucketArn));
        put("later");
        assertDelivered(to, "later", "revoked");
    }

    @Test
    void aRulesPolicyTargetNeedsTheKeysPolicyToNameEventBridge() {
        assertRuleDeliversOnlyWithoutACondition(null);
    }

    @Test
    void aRulesRoleTargetNeedsTheRoleToUseTheKey() {
        Destination to = destination(key);
        String deliver = IamTestPolicies.allow("\"" + action() + "\"", to.arn());
        Role role = account.role(IamTestPolicies.trustService("events.amazonaws.com"), deliver);
        target(to, role.arn());
        putEvent("refused");
        assertNothingArrived(to);

        account.setPolicy(role, IamTestPolicies.both(deliver,
                IamTestPolicies.allow("[\"kms:GenerateDataKey\",\"kms:Decrypt\"]", key)));
        putEvent("delivered");
        assertDelivered(to, "delivered", "refused");
    }

    /**
     * A rule's events arrive once the key's policy names EventBridge, and before that not: neither where the policy
     * doesn't name it nor, where {@code condition} isn't null, where it does for that source.
     */
    protected void assertRuleDeliversOnlyWithoutACondition(String condition) {
        Destination to = destination(key);
        letDeliver(to, "events", ruleArn);
        target(to, null);
        if (condition != null) {
            keyPolicy(service("events", BOTH, condition));
        }
        putEvent("refused");
        assertNothingArrived(to);

        keyPolicy(service("events", BOTH, null));
        putEvent("delivered");
        assertDelivered(to, "delivered", "refused");
    }

    protected String ruleArn() {
        return ruleArn;
    }

    /** Leaves the key to the account, and has {@code statements} beside that. */
    protected void keyPolicy(String... statements) {
        String administers = """
                {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"}"""
                .formatted(account.id());
        kms.putKeyPolicy(request -> request.keyId(key).policy(EnforcementFixtures.policyOf(
                Stream.concat(Stream.of(administers), Stream.of(statements)).collect(Collectors.joining(",")))));
    }

    /** Lets {@code service} do {@code actions} with the key, for {@code source} alone where that isn't null. */
    protected static String service(String service, String actions, String source) {
        return "{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"" + service + ".amazonaws.com\"},\"Action\":"
                + actions + ",\"Resource\":\"*\"" + (source == null ? "" : ",\"Condition\":" + from(source)) + "}";
    }

    /** Gives {@code destination} a policy that lets {@code service} deliver to it for {@code source}, and no more. */
    protected void letDeliver(Destination destination, String service, String source) {
        setPolicy(destination, deliveries(action(), destination.arn(), service, source));
    }

    protected static String deliveries(String action, String arn, String service, String source) {
        return EnforcementFixtures.policyOf("""
                {"Effect":"Allow","Principal":{"Service":"%s.amazonaws.com"},"Action":"%s","Resource":"%s",
                "Condition":%s}""".formatted(service, action, arn, from(source)));
    }

    private static String from(String source) {
        return "{\"ArnLike\":{\"aws:SourceArn\":\"" + source + "\"}}";
    }

    protected Destination queue(Map<QueueAttributeName, String> attributes) {
        String queue = sqs.createQueue(request -> request.queueName("queue-" + UUID.randomUUID())
                .attributes(attributes)).queueUrl();
        return new Destination(sqs.getQueueAttributes(request -> request.queueUrl(queue)
                .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN), queue);
    }

    protected void setQueuePolicy(Destination queue, String policy) {
        sqs.setQueueAttributes(request -> request.queueUrl(queue.queue())
                .attributes(Map.of(QueueAttributeName.POLICY, policy)));
    }

    /** Subscribes {@code queue} to {@code topic}, whose messages it gets as they were published. */
    protected void subscribe(Destination queue, String topic) {
        setQueuePolicy(queue, deliveries("sqs:SendMessage", queue.arn(), "sns", topic));
        sns.subscribe(request -> request.topicArn(topic).protocol("sqs").endpoint(queue.arn())
                .attributes(Map.of("RawMessageDelivery", "true")));
    }

    /** The queue is empty, and what it gets later stays in it. */
    protected void assertNothingArrived(Destination destination) {
        assertThat(sqs.receiveMessage(request -> request.queueUrl(destination.queue()).maxNumberOfMessages(10)
                .visibilityTimeout(0)).messages().stream().map(Message::body).toList(), is(empty()));
    }

    /** A message that says {@code text} arrives, and no message has come that says {@code refused}. */
    protected void assertDelivered(Destination destination, String text, String... refused) {
        List<String> bodies = new ArrayList<>();
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(50)).until(() -> {
            for (Message message : sqs.receiveMessage(request -> request.queueUrl(destination.queue())
                    .maxNumberOfMessages(10)).messages()) {
                bodies.add(message.body());
                sqs.deleteMessage(request -> request.queueUrl(destination.queue())
                        .receiptHandle(message.receiptHandle()));
            }
            return bodies.stream().anyMatch(body -> body.contains(text));
        });
        for (String other : refused) {
            assertThat(bodies, not(hasItem(containsString(other))));
        }
    }

    private void notifyOf(NotificationConfiguration notification) {
        s3.putBucketNotificationConfiguration(
                request -> request.bucket(bucket).notificationConfiguration(notification));
    }

    private void put(String object) {
        s3.putObject(request -> request.bucket(bucket).key(object), RequestBody.fromString(object));
    }

    private void target(Destination destination, String role) {
        events.putRule(request -> request.name(rule).eventPattern("{\"source\":[\"" + rule + "\"]}"));
        events.putTargets(request -> request.rule(rule).targets(
                Target.builder().id("receiver").arn(destination.arn()).roleArn(role).build()));
    }

    private void putEvent(String note) {
        events.putEvents(request -> request.entries(entry -> entry.source(rule).detailType("check")
                .detail("{\"note\":\"" + note + "\"}")));
    }
}
