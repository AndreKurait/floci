package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@QuarkusTest
class EventBridgeTopicTargetIntegrationTest {

    private static final String NAME = "eb-topic-target";

    @Test
    void theNotificationOfARulesTopicHasNoSubject() {
        try (EventBridgeClient events = AwsTestClients.create(EventBridgeClient.builder(), "test", Region.US_EAST_1);
             SnsClient sns = AwsTestClients.create(SnsClient.builder(), "test", Region.US_EAST_1);
             SqsClient sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1)) {
            String queueUrl = sqs.createQueue(request -> request.queueName(NAME)).queueUrl();
            String topicArn = sns.createTopic(request -> request.name(NAME)).topicArn();
            sns.subscribe(request -> request.topicArn(topicArn).protocol("sqs")
                    .endpoint("arn:aws:sqs:us-east-1:000000000000:" + NAME));
            events.putRule(request -> request.name(NAME).eventPattern("{\"source\":[\"" + NAME + "\"]}"));
            events.putTargets(request -> request.rule(NAME)
                    .targets(target -> target.id("topic").arn(topicArn).input("\"order placed\"")));

            events.putEvents(request -> request
                    .entries(entry -> entry.source(NAME).detailType("t").detail("{}")));

            JsonPath notification = new JsonPath(
                    sqs.receiveMessage(request -> request.queueUrl(queueUrl)).messages().getFirst().body());
            assertEquals("\"order placed\"", notification.getString("Message"));
            assertFalse(notification.getMap("").containsKey("Subject"));
        }
    }
}
