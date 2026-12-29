package io.floci.aws.services.sqs;

import io.floci.aws.testing.ServiceDeliveryKeyContract;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.model.NotificationConfiguration;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@link ServiceDeliveryKeyContract} for an encrypted queue, to which SNS delivers too, for a subscription. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class SqsKmsServiceDeliveryIntegrationTest extends ServiceDeliveryKeyContract {

    @Inject
    SqsKeyAuthorizer authorizer;

    /** The AWS managed key's policy can not name a service, so a service sends to such a queue only as AWS refuses. */
    @Test
    void aServiceIsRefusedAQueueOnTheAwsManagedKeyAndNotOneOnSqsOwnedKeysOrNone() {
        Destination managed = destination("alias/aws/sqs");
        Destination owned = queue(Map.of(QueueAttributeName.SQS_MANAGED_SSE_ENABLED, "true"));
        Destination plain = queue(Map.of());
        for (String service : List.of("s3", "events", "sns")) {
            assertEquals(List.of(true, false, false), List.of(refusal(service, managed, bucketArn).isPresent(),
                    refusal(service, owned, bucketArn).isPresent(), refusal(service, plain, bucketArn).isPresent()),
                    service);
        }
    }

    @Test
    void aTopicsSubscriptionNeedsTheQueuesKeyPolicyToNameSns() {
        Destination queue = destination(key);
        String topic = subscribedTopic(queue);
        publish(topic, "refused");
        keyPolicy(service("sns", BOTH, null));
        publish(topic, "delivered");
        assertDelivered(queue, "delivered", "refused");
    }

    @Test
    void aTopicsSubscriptionIsNotDeliveredWhileTheQueuesKeyIsNotEnabled() {
        Destination queue = destination(key);
        String topic = subscribedTopic(queue);
        keyPolicy(service("sns", BOTH, null));
        kms.disableKey(request -> request.keyId(key));
        publish(topic, "refused");
        kms.enableKey(request -> request.keyId(key));
        publish(topic, "delivered");
        assertDelivered(queue, "delivered", "refused");
    }

    private String subscribedTopic(Destination queue) {
        String topic = sns.createTopic(request -> request.name("topic")).topicArn();
        subscribe(queue, topic);
        return topic;
    }

    private void publish(String topic, String message) {
        sns.publish(request -> request.topicArn(topic).message(message));
    }

    @Override
    protected Destination destination(String key) {
        return queue(Map.of(QueueAttributeName.KMS_MASTER_KEY_ID, key));
    }

    @Override
    protected String action() {
        return "sqs:SendMessage";
    }

    @Override
    protected void setPolicy(Destination destination, String policy) {
        setQueuePolicy(destination, policy);
    }

    @Override
    protected Optional<String> refusal(String service, Destination destination, String source) {
        return authorizer.serviceRefusal(service, destination.arn(), source, account.id());
    }

    @Override
    protected String otherService() {
        return "sns";
    }

    @Override
    protected NotificationConfiguration notification(Destination destination, String event) {
        return NotificationConfiguration.builder().queueConfigurations(queue -> queue.id("events")
                .queueArn(destination.arn()).eventsWithStrings(event)).build();
    }
}
