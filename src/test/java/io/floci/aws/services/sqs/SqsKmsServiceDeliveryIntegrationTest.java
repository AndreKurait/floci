package io.floci.aws.services.sqs;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.PutEventsRequestEntry;
import software.amazon.awssdk.services.eventbridge.model.Target;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.utils.SdkAutoCloseable;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A service that sends to an encrypted queue for the account, S3 for a bucket's events, EventBridge for a rule's
 * target and SNS for a topic's subscription, has no policies of its own: AWS decides it by the key's policy naming
 * the service principal (the guides' "Configuring AWS KMS permissions" sections, with {@code kms:Decrypt} and
 * {@code kms:GenerateDataKey} for each), or for an EventBridge target that names a role by the role's.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class SqsKmsServiceDeliveryIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.US_EAST_1;
    private static final String ROOT = "{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCOUNT
            + ":root\"},\"Action\":\"kms:*\",\"Resource\":\"*\"}";
    private static final String EVENTS_TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"Service\":\"events.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    SqsKeyAuthorizer authorizer;

    @Test
    void aServiceNeedsTheKeysPolicyToNameItWithBothActions() {
        String key = key();
        String queueArn = arn(queue(key));
        String bucketArn = "arn:aws:s3:::" + uuid();
        String other = "arn:aws:s3:::" + uuid();

        assertThat(authorizer.serviceRefusal("s3", queueArn, bucketArn, ACCOUNT).orElse(""), containsString(key));

        keyPolicy(key, service("s3.amazonaws.com", "\"kms:GenerateDataKey\"", null));
        assertThat(authorizer.serviceRefusal("s3", queueArn, bucketArn, ACCOUNT).orElse(""),
                containsString("kms:Decrypt"));

        keyPolicy(key, service("s3.amazonaws.com", "[\"kms:GenerateDataKey*\",\"kms:Decrypt\"]", bucketArn));
        assertThat(authorizer.serviceRefusal("s3", queueArn, bucketArn, ACCOUNT).isEmpty(), is(true));
        assertThat(authorizer.serviceRefusal("s3", queueArn, other, ACCOUNT).isPresent(), is(true));
        assertThat(authorizer.serviceRefusal("events", queueArn, bucketArn, ACCOUNT).isPresent(), is(true));
        assertThat(authorizer.serviceRefusal("sns", queueArn, bucketArn, ACCOUNT).isPresent(), is(true));

        keyPolicy(key, service("sns.amazonaws.com", "[\"kms:GenerateDataKey*\",\"kms:Decrypt\"]", null));
        assertThat(authorizer.serviceRefusal("sns", queueArn, bucketArn, ACCOUNT).isEmpty(), is(true));
        assertThat(authorizer.serviceRefusal("s3", queueArn, bucketArn, ACCOUNT).isPresent(), is(true));
    }

    /** The AWS managed key's policy can not name a service, so a service sends to such a queue only as AWS refuses. */
    @Test
    void aServiceIsRefusedAQueueOnTheAwsManagedKeyAndNotOneOnSqsOwnedKeysOrNone() {
        String managed = arn(queue(Map.of(QueueAttributeName.KMS_MASTER_KEY_ID, "alias/aws/sqs")));
        String owned = arn(queue(Map.of(QueueAttributeName.SQS_MANAGED_SSE_ENABLED, "true")));
        String plain = arn(queue(Map.of()));
        String source = "arn:aws:s3:::" + uuid();
        for (String service : List.of("s3", "events", "sns")) {
            assertThat(service, authorizer.serviceRefusal(service, managed, source, ACCOUNT).isPresent(), is(true));
            assertThat(service, authorizer.serviceRefusal(service, owned, source, ACCOUNT).isPresent(), is(false));
            assertThat(service, authorizer.serviceRefusal(service, plain, source, ACCOUNT).isPresent(), is(false));
        }
    }

    @Test
    void aBucketNotificationNeedsTheQueuesKeyPolicyToNameS3() {
        String key = key();
        String queue = queue(key);
        String queueArn = arn(queue);
        String bucket = "sqs-kms-" + uuid();
        String bucketArn = "arn:aws:s3:::" + bucket;
        S3Client s3 = client(S3Client.builder().forcePathStyle(true));
        s3.createBucket(r -> r.bucket(bucket));
        cleanup.register(() -> s3.deleteBucket(r -> r.bucket(bucket)));
        queuePolicy(queue, "s3.amazonaws.com", bucketArn);

        S3Exception refused = assertThrows(S3Exception.class, () -> s3.putBucketNotificationConfiguration(
                r -> r.bucket(bucket).notificationConfiguration(c -> c.queueConfigurations(q -> q.id("events")
                        .queueArn(queueArn).eventsWithStrings("s3:ObjectCreated:*")))));
        assertEquals(400, refused.statusCode(), refused.getMessage());
        assertThat(refused.getMessage(), containsString("destination"));

        String grant = service("s3.amazonaws.com", "[\"kms:GenerateDataKey*\",\"kms:Decrypt\"]", bucketArn);
        keyPolicy(key, grant);
        s3.putBucketNotificationConfiguration(r -> r.bucket(bucket).notificationConfiguration(
                c -> c.queueConfigurations(q -> q.id("events").queueArn(queueArn)
                        .eventsWithStrings("s3:ObjectCreated:*"))));
        for (String name : List.of("first", "revoked", "later")) {
            cleanup.register(() -> s3.deleteObject(r -> r.bucket(bucket).key(name)));
        }
        assertThat(bodiesOf(queue, 1), hasItem(containsString("s3:TestEvent")));
        s3.putObject(r -> r.bucket(bucket).key("first"), RequestBody.fromString("a"));
        assertThat(bodiesOf(queue, 1), hasItem(containsString("first")));

        // The configuration the bucket already holds stops reaching a queue whose key no longer names S3.
        keyPolicy(key);
        s3.putObject(r -> r.bucket(bucket).key("revoked"), RequestBody.fromString("b"));
        keyPolicy(key, grant);
        s3.putObject(r -> r.bucket(bucket).key("later"), RequestBody.fromString("c"));
        List<String> bodies = bodiesOf(queue, 1);
        assertThat(bodies, hasItem(containsString("later")));
        assertThat(bodies, not(hasItem(containsString("revoked"))));
    }

    @Test
    void aRulesPolicyTargetNeedsTheQueuesKeyPolicyToNameEventBridge() {
        String key = key();
        String queue = queue(key);
        String rule = "sqs-kms-" + uuid();
        String ruleArn = AwsArnUtils.Arn.of("events", REGION.id(), ACCOUNT, "rule/" + rule).toString();
        queuePolicy(queue, "events.amazonaws.com", ruleArn);
        EventBridgeClient events = target(rule, arn(queue), null);

        events.putEvents(r -> r.entries(event(rule, "refused")));
        assertThat(received(queue), is(empty()));

        keyPolicy(key, service("events.amazonaws.com", "[\"kms:GenerateDataKey*\",\"kms:Decrypt\"]", null));
        events.putEvents(r -> r.entries(event(rule, "delivered")));
        List<String> bodies = bodiesOf(queue, 1);
        assertThat(bodies, hasItem(containsString("delivered")));
        assertThat(bodies, not(hasItem(containsString("refused"))));
    }

    @Test
    void aRulesRoleTargetNeedsTheRoleToUseTheQueuesKey() {
        String key = key();
        String queue = queue(key);
        String queueArn = arn(queue);
        String rule = "sqs-kms-" + uuid();
        IamClient iam = client(IamClient.builder());
        String role = iam.createRole(r -> r.roleName(rule).assumeRolePolicyDocument(EVENTS_TRUST)).role().arn();
        cleanup.register(() -> iam.deleteRole(r -> r.roleName(rule)));
        cleanup.register(() -> iam.deleteRolePolicy(r -> r.roleName(rule).policyName("send")));
        iam.putRolePolicy(r -> r.roleName(rule).policyName("send").policyDocument(
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sqs:SendMessage\","
                        + "\"Resource\":\"" + queueArn + "\"}]}"));
        EventBridgeClient events = target(rule, queueArn, role);

        events.putEvents(r -> r.entries(event(rule, "refused")));
        assertThat(received(queue), is(empty()));

        iam.putRolePolicy(r -> r.roleName(rule).policyName("send").policyDocument(
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sqs:SendMessage\","
                        + "\"Resource\":\"" + queueArn + "\"},{\"Effect\":\"Allow\",\"Action\":["
                        + "\"kms:GenerateDataKey\",\"kms:Decrypt\"],\"Resource\":\"" + key + "\"}]}"));
        events.putEvents(r -> r.entries(event(rule, "delivered")));
        List<String> bodies = bodiesOf(queue, 1);
        assertThat(bodies, hasItem(containsString("delivered")));
        assertThat(bodies, not(hasItem(containsString("refused"))));
    }

    @Test
    void aTopicsSubscriptionNeedsTheQueuesKeyPolicyToNameSns() {
        String key = key();
        String queue = queue(key);
        String queueArn = arn(queue);
        SnsClient sns = client(SnsClient.builder());
        String topic = sns.createTopic(r -> r.name("sqs-kms-" + uuid())).topicArn();
        cleanup.register(() -> sns.deleteTopic(r -> r.topicArn(topic)));
        queuePolicy(queue, "sns.amazonaws.com", topic);
        String subscription = sns.subscribe(r -> r.topicArn(topic).protocol("sqs").endpoint(queueArn)
                .returnSubscriptionArn(true)).subscriptionArn();
        cleanup.register(() -> sns.unsubscribe(r -> r.subscriptionArn(subscription)));
        sns.setSubscriptionAttributes(r -> r.subscriptionArn(subscription).attributeName("RawMessageDelivery")
                .attributeValue("true"));

        sns.publish(r -> r.topicArn(topic).message("refused-" + uuid()));

        keyPolicy(key, service("sns.amazonaws.com", "[\"kms:GenerateDataKey*\",\"kms:Decrypt\"]", null));
        String body = "delivered-" + uuid();
        sns.publish(r -> r.topicArn(topic).message(body));
        List<String> bodies = bodiesOf(queue, 1);
        assertThat(bodies, hasItem(body));
        assertThat(bodies, not(hasItem(containsString("refused-"))));
    }

    @Test
    void aServiceIsRefusedAQueueWhoseKeyIsNotEnabledUntilItIsEnabledAgain() {
        String key = key();
        String queueArn = arn(queue(key));
        String bucketArn = "arn:aws:s3:::" + uuid();
        KmsClient kms = client(KmsClient.builder());
        keyPolicy(key, service("s3.amazonaws.com", "[\"kms:GenerateDataKey*\",\"kms:Decrypt\"]", bucketArn));
        assertThat(authorizer.serviceRefusal("s3", queueArn, bucketArn, ACCOUNT).isEmpty(), is(true));

        kms.disableKey(r -> r.keyId(key));
        assertThat(authorizer.serviceRefusal("s3", queueArn, bucketArn, ACCOUNT).orElse(""),
                containsString("is disabled"));

        kms.enableKey(r -> r.keyId(key));
        assertThat(authorizer.serviceRefusal("s3", queueArn, bucketArn, ACCOUNT).isEmpty(), is(true));
    }

    @Test
    void aTopicsSubscriptionIsNotDeliveredWhileTheQueuesKeyIsNotEnabled() {
        String key = key();
        String queue = queue(key);
        String queueArn = arn(queue);
        KmsClient kms = client(KmsClient.builder());
        SnsClient sns = client(SnsClient.builder());
        String topic = sns.createTopic(r -> r.name("sqs-kms-" + uuid())).topicArn();
        cleanup.register(() -> sns.deleteTopic(r -> r.topicArn(topic)));
        queuePolicy(queue, "sns.amazonaws.com", topic);
        keyPolicy(key, service("sns.amazonaws.com", "[\"kms:GenerateDataKey*\",\"kms:Decrypt\"]", null));
        String subscription = sns.subscribe(r -> r.topicArn(topic).protocol("sqs").endpoint(queueArn)
                .returnSubscriptionArn(true)).subscriptionArn();
        cleanup.register(() -> sns.unsubscribe(r -> r.subscriptionArn(subscription)));
        sns.setSubscriptionAttributes(r -> r.subscriptionArn(subscription).attributeName("RawMessageDelivery")
                .attributeValue("true"));

        kms.disableKey(r -> r.keyId(key));
        sns.publish(r -> r.topicArn(topic).message("refused-" + uuid()));

        kms.enableKey(r -> r.keyId(key));
        String body = "delivered-" + uuid();
        sns.publish(r -> r.topicArn(topic).message(body));
        List<String> bodies = bodiesOf(queue, 1);
        assertThat(bodies, hasItem(body));
        assertThat(bodies, not(hasItem(containsString("refused-"))));
    }

    private static PutEventsRequestEntry event(String source, String detail) {
        return PutEventsRequestEntry.builder().source(source).detailType("check")
                .detail("{\"note\":\"" + detail + "\"}").build();
    }

    /** A rule matching events of {@code source} with a target on {@code targetArn}, as {@code roleArn} when given. */
    private EventBridgeClient target(String source, String targetArn, String roleArn) {
        EventBridgeClient events = client(EventBridgeClient.builder());
        events.putRule(r -> r.name(source).eventPattern("{\"source\":[\"" + source + "\"]}"));
        cleanup.register(() -> events.deleteRule(r -> r.name(source)));
        cleanup.register(() -> events.removeTargets(r -> r.rule(source).ids("receiver")));
        events.putTargets(r -> r.rule(source).targets(
                Target.builder().id("receiver").arn(targetArn).roleArn(roleArn).build()));
        return events;
    }

    /** A key policy keeping the account's root, with {@code statements} next to it. */
    private void keyPolicy(String key, String... statements) {
        List<String> all = new ArrayList<>(List.of(ROOT));
        all.addAll(List.of(statements));
        client(KmsClient.builder()).putKeyPolicy(r -> r.keyId(key).policy("{\"Version\":\"2012-10-17\","
                + "\"Statement\":[" + String.join(",", all) + "]}"));
    }

    /** A statement allowing the service principal {@code principal} {@code actions} on the key, from {@code source}. */
    private static String service(String principal, String actions, String source) {
        return "{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"" + principal + "\"},\"Action\":" + actions
                + ",\"Resource\":\"*\"" + (source == null ? "" : ",\"Condition\":{\"ArnLike\":{\"aws:SourceArn\":\""
                + source + "\"}}") + "}";
    }

    private void queuePolicy(String queue, String principal, String sourceArn) {
        client(SqsClient.builder()).setQueueAttributes(r -> r.queueUrl(queue).attributes(Map.of(
                QueueAttributeName.POLICY, "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                        + "\"Principal\":{\"Service\":\"" + principal + "\"},\"Action\":\"sqs:SendMessage\","
                        + "\"Resource\":\"" + arn(queue) + "\",\"Condition\":{\"ArnLike\":{\"aws:SourceArn\":\""
                        + sourceArn + "\"}}}]}")));
    }

    /** What the queue holds now, left in it. */
    private List<String> received(String queue) {
        return client(SqsClient.builder()).receiveMessage(r -> r.queueUrl(queue).maxNumberOfMessages(10)
                .visibilityTimeout(0)).messages().stream().map(Message::body).toList();
    }

    /** The bodies of at least {@code count} messages, taken out of the queue. */
    private List<String> bodiesOf(String queue, int count) {
        SqsClient sqs = client(SqsClient.builder());
        List<String> bodies = new ArrayList<>();
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(50)).until(() -> {
            for (Message message : sqs.receiveMessage(r -> r.queueUrl(queue).maxNumberOfMessages(10)).messages()) {
                bodies.add(message.body());
                sqs.deleteMessage(r -> r.queueUrl(queue).receiptHandle(message.receiptHandle()));
            }
            return bodies.size() >= count;
        });
        return bodies;
    }

    private String key() {
        return client(KmsClient.builder()).createKey(r -> r.description("queue key")).keyMetadata().arn();
    }

    private String queue(String keyId) {
        return queue(Map.of(QueueAttributeName.KMS_MASTER_KEY_ID, keyId));
    }

    private String queue(Map<QueueAttributeName, String> attributes) {
        return client(SqsClient.builder()).createQueue(r -> r.queueName("sqs-kms-" + uuid())
                .attributes(attributes)).queueUrl();
    }

    private String arn(String queue) {
        return client(SqsClient.builder()).getQueueAttributes(r -> r.queueUrl(queue)
                .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
    }

    /** A client of the account's administrator, closed when the test ends. */
    private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkAutoCloseable> C client(
            B builder) {
        C client = AwsTestClients.create(builder, "test", REGION, endpoint);
        cleanup.register(client::close);
        return client;
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
