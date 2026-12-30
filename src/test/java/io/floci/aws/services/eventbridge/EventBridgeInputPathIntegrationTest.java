package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.sqs.SqsClient;

import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class EventBridgeInputPathIntegrationTest {

    private static final String NAME = "eb-input-path";

    @Test
    void anInputPathToAStringDeliversItAsJson() {
        try (EventBridgeClient events = AwsTestClients.create(EventBridgeClient.builder(), "test", Region.US_EAST_1);
             SqsClient sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1)) {
            String queueUrl = sqs.createQueue(request -> request.queueName(NAME)).queueUrl();
            events.putRule(request -> request.name(NAME).eventPattern("{\"source\":[\"" + NAME + "\"]}"));
            events.putTargets(request -> request.rule(NAME).targets(target -> target.id("queue")
                    .arn("arn:aws:sqs:us-east-1:000000000000:" + NAME).inputPath("$.detail.who")));

            events.putEvents(request -> request
                    .entries(entry -> entry.source(NAME).detailType("t").detail("{\"who\":\"alice\"}")));

            assertEquals("\"alice\"",
                    sqs.receiveMessage(request -> request.queueUrl(queueUrl)).messages().getFirst().body());
        }
    }
}
