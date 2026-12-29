package io.floci.aws.services.sns;

import io.floci.aws.testing.ServiceDeliveryKeyContract;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.s3.model.NotificationConfiguration;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@link ServiceDeliveryKeyContract} for an encrypted topic, to which CloudWatch publishes too, for an alarm. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class SnsKmsServiceDeliveryIntegrationTest extends ServiceDeliveryKeyContract {

    private static final String ALARM = "load";

    @Inject
    SnsKeyAuthorizer authorizer;

    private final CloudWatchClient cloudWatch = account.client(CloudWatchClient.builder());

    /** The AWS managed key's policy names no service principal, so a service is refused a topic encrypted with it. */
    @Test
    void aServiceIsRefusedATopicOnTheAwsManagedKeyAndNotOneWithNoKey() {
        Destination managed = destination("alias/aws/sns");
        Destination plain = topic(Map.of());
        for (String service : List.of("s3", "events", "cloudwatch")) {
            assertEquals(List.of(true, false), List.of(refusal(service, managed, bucketArn).isPresent(),
                    refusal(service, plain, bucketArn).isPresent()), service);
        }
    }

    /** The SNS guide does not support aws:SourceArn on a key policy for EventBridge to an encrypted topic. */
    @Test
    void aRulesPolicyTargetIsNotDeliveredUnderAKeyPolicyConditionedOnTheRule() {
        assertRuleDeliversOnlyWithoutACondition(ruleArn());
    }

    @Test
    void anAlarmActionNeedsTheTopicsKeyPolicyToNameCloudWatch() {
        Destination topic = destination(key);
        createAlarm(topic);
        setAlarm("ALARM", "refused");
        assertNothingArrived(topic);

        keyPolicy(service("cloudwatch", BOTH, null));
        setAlarm("OK", "reset");
        setAlarm("ALARM", "delivered");
        assertDelivered(topic, "delivered", "refused");
    }

    @Test
    void anAlarmActionIsNotPublishedWhileTheTopicsKeyIsNotEnabled() {
        Destination topic = destination(key);
        keyPolicy(service("cloudwatch", BOTH, null));
        createAlarm(topic);
        kms.disableKey(request -> request.keyId(key));
        setAlarm("ALARM", "refused");
        assertNothingArrived(topic);

        kms.enableKey(request -> request.keyId(key));
        setAlarm("OK", "reset");
        setAlarm("ALARM", "delivered");
        assertDelivered(topic, "delivered", "refused");
    }

    /**
     * A new topic's policy lets its owner's alarms publish, as the Amazon SNS guide lists CloudWatch among the services
     * setting {@code aws:SourceOwner}; one that replaces it has to let {@code cloudwatch.amazonaws.com}.
     */
    @Test
    void anAlarmActionNeedsTheTopicsPolicyToLetCloudWatchPublishForTheAlarm() {
        Destination topic = topic(Map.of());
        String alarmArn = "arn:aws:cloudwatch:us-east-1:" + account.id() + ":alarm:" + ALARM;
        createAlarm(topic);
        setAlarm("ALARM", "by the default policy");
        assertDelivered(topic, "by the default policy");

        letDeliver(topic, "cloudwatch", alarmArn + "-other");
        setAlarm("OK", "for another alarm");
        letDeliver(topic, "s3", alarmArn);
        setAlarm("ALARM", "for another service");
        assertNothingArrived(topic);

        letDeliver(topic, "cloudwatch", alarmArn);
        setAlarm("OK", "for this alarm");
        assertDelivered(topic, "for this alarm");
    }

    private void createAlarm(Destination topic) {
        cloudWatch.putMetricAlarm(request -> request.alarmName(ALARM).namespace("Custom/Sns").metricName("Load")
                .statistic("Average").period(60).evaluationPeriods(1).threshold(70.0)
                .comparisonOperator("GreaterThanThreshold").treatMissingData("ignore").alarmActions(topic.arn())
                .okActions(topic.arn()));
    }

    private void setAlarm(String state, String reason) {
        cloudWatch.setAlarmState(request -> request.alarmName(ALARM).stateValue(state).stateReason(reason));
    }

    private Destination topic(Map<String, String> attributes) {
        String topic = sns.createTopic(request -> request.name("topic-" + UUID.randomUUID()).attributes(attributes))
                .topicArn();
        Destination queue = queue(Map.of());
        subscribe(queue, topic);
        return new Destination(topic, queue.queue());
    }

    @Override
    protected Destination destination(String key) {
        return topic(Map.of("KmsMasterKeyId", key));
    }

    @Override
    protected String action() {
        return "sns:Publish";
    }

    @Override
    protected void setPolicy(Destination destination, String policy) {
        sns.setTopicAttributes(request -> request.topicArn(destination.arn()).attributeName("Policy")
                .attributeValue(policy));
    }

    @Override
    protected Optional<String> refusal(String service, Destination destination, String source) {
        return authorizer.serviceRefusal(service, destination.arn(), source, account.id());
    }

    @Override
    protected String otherService() {
        return "cloudwatch";
    }

    @Override
    protected NotificationConfiguration notification(Destination destination, String event) {
        return NotificationConfiguration.builder().topicConfigurations(topic -> topic.id("events")
                .topicArn(destination.arn()).eventsWithStrings(event)).build();
    }
}
