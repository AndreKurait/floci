package io.floci.aws.services.sns;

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
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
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
 * A service that publishes to an encrypted topic for the account, S3 for a bucket's events, EventBridge for a rule's
 * target and CloudWatch for an alarm's action, has no policies of its own: AWS decides it by the key's policy naming
 * the service principal (the Amazon SNS guide's "Configuring AWS KMS permissions" section, with
 * {@code kms:GenerateDataKey*} and {@code kms:Decrypt}), or for an EventBridge target that names a role by the role's.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class SnsKmsServiceDeliveryIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.US_EAST_1;
    private static final String ROOT = "{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCOUNT
            + ":root\"},\"Action\":\"kms:*\",\"Resource\":\"*\"}";
    private static final String EVENTS_TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"Service\":\"events.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";
    private static final String PUBLISHER_ACTIONS = "[\"kms:GenerateDataKey*\",\"kms:Decrypt\"]";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    SnsKeyAuthorizer authorizer;

    @Test
    void aServiceNeedsTheKeysPolicyToNameItWithBothActions() {
        String key = key();
        String topicArn = topic(key);
        String bucketArn = "arn:aws:s3:::" + uuid();
        String other = "arn:aws:s3:::" + uuid();

        assertThat(authorizer.serviceRefusal("s3", topicArn, bucketArn, ACCOUNT).orElse(""), containsString(key));

        keyPolicy(key, service("s3.amazonaws.com", "\"kms:GenerateDataKey\"", null));
        assertThat(authorizer.serviceRefusal("s3", topicArn, bucketArn, ACCOUNT).orElse(""),
                containsString("kms:Decrypt"));

        keyPolicy(key, service("s3.amazonaws.com", PUBLISHER_ACTIONS, bucketArn));
        assertThat(authorizer.serviceRefusal("s3", topicArn, bucketArn, ACCOUNT).isEmpty(), is(true));
        assertThat(authorizer.serviceRefusal("s3", topicArn, other, ACCOUNT).isPresent(), is(true));
        assertThat(authorizer.serviceRefusal("events", topicArn, bucketArn, ACCOUNT).isPresent(), is(true));
        assertThat(authorizer.serviceRefusal("cloudwatch", topicArn, bucketArn, ACCOUNT).isPresent(), is(true));

        keyPolicy(key, service("cloudwatch.amazonaws.com", PUBLISHER_ACTIONS, null));
        assertThat(authorizer.serviceRefusal("cloudwatch", topicArn, bucketArn, ACCOUNT).isEmpty(), is(true));
        assertThat(authorizer.serviceRefusal("s3", topicArn, bucketArn, ACCOUNT).isPresent(), is(true));
    }

    /** The AWS managed key's policy names no service principal, so a service is refused a topic encrypted with it. */
    @Test
    void aServiceIsRefusedATopicOnTheAwsManagedKeyAndNotOneWithNoKey() {
        String managed = topic("alias/aws/sns");
        String plain = topic(null);
        String source = "arn:aws:s3:::" + uuid();
        for (String service : List.of("s3", "events", "cloudwatch")) {
            assertThat(service, authorizer.serviceRefusal(service, managed, source, ACCOUNT).isPresent(), is(true));
            assertThat(service, authorizer.serviceRefusal(service, plain, source, ACCOUNT).isPresent(), is(false));
        }
    }

    @Test
    void aBucketNotificationNeedsTheTopicsKeyPolicyToNameS3() {
        String key = key();
        String topicArn = topic(key);
        String queue = subscribedQueue(topicArn);
        String bucket = "sns-kms-" + uuid();
        String bucketArn = "arn:aws:s3:::" + bucket;
        S3Client s3 = client(S3Client.builder().forcePathStyle(true));
        s3.createBucket(r -> r.bucket(bucket));
        cleanup.register(() -> s3.deleteBucket(r -> r.bucket(bucket)));
        topicPolicy(topicArn, "s3.amazonaws.com", bucketArn);

        S3Exception refused = assertThrows(S3Exception.class, () -> s3.putBucketNotificationConfiguration(
                r -> r.bucket(bucket).notificationConfiguration(c -> c.topicConfigurations(t -> t.id("events")
                        .topicArn(topicArn).eventsWithStrings("s3:ObjectCreated:*")))));
        assertEquals(400, refused.statusCode(), refused.getMessage());
        assertThat(refused.getMessage(), containsString("destination"));

        String grant = service("s3.amazonaws.com", PUBLISHER_ACTIONS, bucketArn);
        keyPolicy(key, grant);
        s3.putBucketNotificationConfiguration(r -> r.bucket(bucket).notificationConfiguration(
                c -> c.topicConfigurations(t -> t.id("events").topicArn(topicArn)
                        .eventsWithStrings("s3:ObjectCreated:*"))));
        for (String name : List.of("first", "revoked", "later")) {
            cleanup.register(() -> s3.deleteObject(r -> r.bucket(bucket).key(name)));
        }
        s3.putObject(r -> r.bucket(bucket).key("first"), RequestBody.fromString("a"));
        assertThat(bodiesOf(queue, 1), hasItem(containsString("first")));

        // The configuration the bucket already holds stops reaching a topic whose key no longer names S3.
        keyPolicy(key);
        s3.putObject(r -> r.bucket(bucket).key("revoked"), RequestBody.fromString("b"));
        keyPolicy(key, grant);
        s3.putObject(r -> r.bucket(bucket).key("later"), RequestBody.fromString("c"));
        List<String> bodies = bodiesOf(queue, 1);
        assertThat(bodies, hasItem(containsString("later")));
        assertThat(bodies, not(hasItem(containsString("revoked"))));
    }

    @Test
    void aRulesPolicyTargetNeedsTheTopicsKeyPolicyToNameEventBridge() {
        String key = key();
        String topicArn = topic(key);
        String queue = subscribedQueue(topicArn);
        String rule = "sns-kms-" + uuid();
        String ruleArn = AwsArnUtils.Arn.of("events", REGION.id(), ACCOUNT, "rule/" + rule).toString();
        topicPolicy(topicArn, "events.amazonaws.com", ruleArn);
        EventBridgeClient events = target(rule, topicArn, null);

        events.putEvents(r -> r.entries(event(rule, "refused")));
        assertThat(received(queue), is(empty()));

        keyPolicy(key, service("events.amazonaws.com", PUBLISHER_ACTIONS, null));
        events.putEvents(r -> r.entries(event(rule, "delivered")));
        List<String> bodies = bodiesOf(queue, 1);
        assertThat(bodies, hasItem(containsString("delivered")));
        assertThat(bodies, not(hasItem(containsString("refused"))));
    }

    /** The SNS guide does not support aws:SourceArn on a key policy for EventBridge to an encrypted topic. */
    @Test
    void aRulesPolicyTargetIsNotDeliveredUnderAKeyPolicyConditionedOnTheRule() {
        String key = key();
        String topicArn = topic(key);
        String queue = subscribedQueue(topicArn);
        String rule = "sns-kms-" + uuid();
        String ruleArn = AwsArnUtils.Arn.of("events", REGION.id(), ACCOUNT, "rule/" + rule).toString();
        topicPolicy(topicArn, "events.amazonaws.com", ruleArn);
        EventBridgeClient events = target(rule, topicArn, null);

        keyPolicy(key, service("events.amazonaws.com", PUBLISHER_ACTIONS, ruleArn));
        events.putEvents(r -> r.entries(event(rule, "conditioned")));
        assertThat(received(queue), is(empty()));

        keyPolicy(key, service("events.amazonaws.com", PUBLISHER_ACTIONS, null));
        events.putEvents(r -> r.entries(event(rule, "delivered")));
        List<String> bodies = bodiesOf(queue, 1);
        assertThat(bodies, hasItem(containsString("delivered")));
        assertThat(bodies, not(hasItem(containsString("conditioned"))));
    }

    @Test
    void aRulesRoleTargetNeedsTheRoleToUseTheTopicsKey() {
        String key = key();
        String topicArn = topic(key);
        String queue = subscribedQueue(topicArn);
        String rule = "sns-kms-" + uuid();
        IamClient iam = client(IamClient.builder());
        String role = iam.createRole(r -> r.roleName(rule).assumeRolePolicyDocument(EVENTS_TRUST)).role().arn();
        cleanup.register(() -> iam.deleteRole(r -> r.roleName(rule)));
        cleanup.register(() -> iam.deleteRolePolicy(r -> r.roleName(rule).policyName("publish")));
        iam.putRolePolicy(r -> r.roleName(rule).policyName("publish").policyDocument(
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sns:Publish\","
                        + "\"Resource\":\"" + topicArn + "\"}]}"));
        EventBridgeClient events = target(rule, topicArn, role);

        events.putEvents(r -> r.entries(event(rule, "refused")));
        assertThat(received(queue), is(empty()));

        iam.putRolePolicy(r -> r.roleName(rule).policyName("publish").policyDocument(
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sns:Publish\","
                        + "\"Resource\":\"" + topicArn + "\"},{\"Effect\":\"Allow\",\"Action\":["
                        + "\"kms:GenerateDataKey\",\"kms:Decrypt\"],\"Resource\":\"" + key + "\"}]}"));
        events.putEvents(r -> r.entries(event(rule, "delivered")));
        List<String> bodies = bodiesOf(queue, 1);
        assertThat(bodies, hasItem(containsString("delivered")));
        assertThat(bodies, not(hasItem(containsString("refused"))));
    }

    @Test
    void anAlarmActionNeedsTheTopicsKeyPolicyToNameCloudWatch() {
        String key = key();
        String topicArn = topic(key);
        String queue = subscribedQueue(topicArn);
        String alarm = "sns-kms-" + uuid();
        CloudWatchClient cloudWatch = client(CloudWatchClient.builder());
        cloudWatch.putMetricAlarm(r -> r.alarmName(alarm).namespace("Custom/SnsKms").metricName("Load")
                .statistic("Average").period(60).evaluationPeriods(1).threshold(70.0)
                .comparisonOperator("GreaterThanThreshold").treatMissingData("ignore").alarmActions(topicArn));
        cleanup.register(() -> cloudWatch.deleteAlarms(r -> r.alarmNames(alarm)));

        cloudWatch.setAlarmState(r -> r.alarmName(alarm).stateValue("ALARM").stateReason("refused"));
        assertThat(received(queue), is(empty()));

        keyPolicy(key, service("cloudwatch.amazonaws.com", PUBLISHER_ACTIONS, null));
        cloudWatch.setAlarmState(r -> r.alarmName(alarm).stateValue("OK").stateReason("reset"));
        cloudWatch.setAlarmState(r -> r.alarmName(alarm).stateValue("ALARM").stateReason("delivered"));
        assertThat(bodiesOf(queue, 1), hasItem(containsString("delivered")));
    }

    /**
     * A new topic's policy lets its owner's alarms publish, as the Amazon SNS guide lists CloudWatch among the services
     * setting {@code aws:SourceOwner}; one that replaces it has to let {@code cloudwatch.amazonaws.com}.
     */
    @Test
    void anAlarmActionNeedsTheTopicsPolicyToLetCloudWatchPublishForTheAlarm() {
        String topicArn = topic(null);
        String queue = subscribedQueue(topicArn);
        String alarm = "sns-policy-" + uuid();
        String alarmArn = "arn:aws:cloudwatch:us-east-1:" + ACCOUNT + ":alarm:" + alarm;
        CloudWatchClient cloudWatch = client(CloudWatchClient.builder());
        cloudWatch.putMetricAlarm(r -> r.alarmName(alarm).namespace("Custom/SnsPolicy").metricName("Load")
                .statistic("Average").period(60).evaluationPeriods(1).threshold(70.0)
                .comparisonOperator("GreaterThanThreshold").treatMissingData("ignore").alarmActions(topicArn)
                .okActions(topicArn));
        cleanup.register(() -> cloudWatch.deleteAlarms(r -> r.alarmNames(alarm)));

        cloudWatch.setAlarmState(r -> r.alarmName(alarm).stateValue("ALARM").stateReason("by the default policy"));
        assertThat(bodiesOf(queue, 1), hasItem(containsString("by the default policy")));

        topicPolicy(topicArn, "cloudwatch.amazonaws.com", alarmArn + "-other");
        cloudWatch.setAlarmState(r -> r.alarmName(alarm).stateValue("OK").stateReason("for another alarm"));
        topicPolicy(topicArn, "s3.amazonaws.com", alarmArn);
        cloudWatch.setAlarmState(r -> r.alarmName(alarm).stateValue("ALARM").stateReason("for another service"));
        assertThat(received(queue), is(empty()));

        topicPolicy(topicArn, "cloudwatch.amazonaws.com", alarmArn);
        cloudWatch.setAlarmState(r -> r.alarmName(alarm).stateValue("OK").stateReason("for this alarm"));
        assertThat(bodiesOf(queue, 1), hasItem(containsString("for this alarm")));
    }

    @Test
    void aServiceIsRefusedATopicWhoseKeyIsNotEnabledUntilItIsEnabledAgain() {
        String key = key();
        String topicArn = topic(key);
        String bucketArn = "arn:aws:s3:::" + uuid();
        KmsClient kms = client(KmsClient.builder());
        keyPolicy(key, service("s3.amazonaws.com", PUBLISHER_ACTIONS, bucketArn));
        assertThat(authorizer.serviceRefusal("s3", topicArn, bucketArn, ACCOUNT).isEmpty(), is(true));

        kms.disableKey(r -> r.keyId(key));
        assertThat(authorizer.serviceRefusal("s3", topicArn, bucketArn, ACCOUNT).orElse(""),
                containsString("is disabled"));

        kms.enableKey(r -> r.keyId(key));
        assertThat(authorizer.serviceRefusal("s3", topicArn, bucketArn, ACCOUNT).isEmpty(), is(true));
    }

    @Test
    void anAlarmActionIsNotPublishedWhileTheTopicsKeyIsNotEnabled() {
        String key = key();
        String topicArn = topic(key);
        String queue = subscribedQueue(topicArn);
        keyPolicy(key, service("cloudwatch.amazonaws.com", PUBLISHER_ACTIONS, null));
        KmsClient kms = client(KmsClient.builder());
        String alarm = "sns-kms-" + uuid();
        CloudWatchClient cloudWatch = client(CloudWatchClient.builder());
        cloudWatch.putMetricAlarm(r -> r.alarmName(alarm).namespace("Custom/SnsKms").metricName("Load")
                .statistic("Average").period(60).evaluationPeriods(1).threshold(70.0)
                .comparisonOperator("GreaterThanThreshold").treatMissingData("ignore").alarmActions(topicArn));
        cleanup.register(() -> cloudWatch.deleteAlarms(r -> r.alarmNames(alarm)));

        kms.disableKey(r -> r.keyId(key));
        cloudWatch.setAlarmState(r -> r.alarmName(alarm).stateValue("ALARM").stateReason("refused"));
        assertThat(received(queue), is(empty()));

        kms.enableKey(r -> r.keyId(key));
        cloudWatch.setAlarmState(r -> r.alarmName(alarm).stateValue("OK").stateReason("reset"));
        cloudWatch.setAlarmState(r -> r.alarmName(alarm).stateValue("ALARM").stateReason("delivered"));
        assertThat(bodiesOf(queue, 1), hasItem(containsString("delivered")));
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

    /** The topic's resource policy letting {@code principal} publish for {@code sourceArn}. */
    private void topicPolicy(String topicArn, String principal, String sourceArn) {
        client(SnsClient.builder()).setTopicAttributes(r -> r.topicArn(topicArn)
                .attributeName("Policy").attributeValue("{\"Version\":\"2012-10-17\",\"Statement\":["
                        + "{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"" + principal + "\"},"
                        + "\"Action\":\"sns:Publish\",\"Resource\":\"" + topicArn + "\","
                        + "\"Condition\":{\"ArnLike\":{\"aws:SourceArn\":\"" + sourceArn + "\"}}}]}"));
    }

    /** A queue receiving what the topic publishes, as it was published. */
    private String subscribedQueue(String topicArn) {
        SqsClient sqs = client(SqsClient.builder());
        String queue = sqs.createQueue(r -> r.queueName("sns-kms-" + uuid())).queueUrl();
        String queueArn = sqs.getQueueAttributes(r -> r.queueUrl(queue).attributeNames(QueueAttributeName.QUEUE_ARN))
                .attributes().get(QueueAttributeName.QUEUE_ARN);
        sqs.setQueueAttributes(r -> r.queueUrl(queue).attributes(Map.of(QueueAttributeName.POLICY,
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":"
                        + "\"sns.amazonaws.com\"},\"Action\":\"sqs:SendMessage\",\"Resource\":\"" + queueArn
                        + "\",\"Condition\":{\"ArnLike\":{\"aws:SourceArn\":\"" + topicArn + "\"}}}]}")));
        SnsClient sns = client(SnsClient.builder());
        String subscription = sns.subscribe(r -> r.topicArn(topicArn).protocol("sqs").endpoint(queueArn)
                .returnSubscriptionArn(true)).subscriptionArn();
        cleanup.register(() -> sns.unsubscribe(r -> r.subscriptionArn(subscription)));
        sns.setSubscriptionAttributes(r -> r.subscriptionArn(subscription).attributeName("RawMessageDelivery")
                .attributeValue("true"));
        return queue;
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
        return client(KmsClient.builder()).createKey(r -> r.description("topic key")).keyMetadata().arn();
    }

    /** A topic encrypted with {@code keyId}, or with none when null; its ARN. */
    private String topic(String keyId) {
        SnsClient sns = client(SnsClient.builder());
        String arn = sns.createTopic(r -> {
            r.name("sns-kms-" + uuid());
            if (keyId != null) {
                r.attributes(Map.of("KmsMasterKeyId", keyId));
            }
        }).topicArn();
        cleanup.register(() -> sns.deleteTopic(r -> r.topicArn(arn)));
        return arn;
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
