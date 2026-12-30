package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class EventBridgeWildcardPathIntegrationTest {

    private static final String NAME = "eb-wildcard-path";
    private static final String IDS = "$.detail.items[*].id";

    @Test
    void aWildcardInAPathDeliversWhatEachElementHas() {
        try (EventBridgeClient events = AwsTestClients.create(EventBridgeClient.builder(), "test", Region.US_EAST_1);
             SqsClient sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1)) {
            String queueUrl = sqs.createQueue(request -> request.queueName(NAME)).queueUrl();
            String queueArn = "arn:aws:sqs:us-east-1:000000000000:" + NAME;
            events.putRule(request -> request.name(NAME).eventPattern("{\"source\":[\"" + NAME + "\"]}"));
            events.putTargets(request -> request.rule(NAME).targets(
                    target -> target.id("path").arn(queueArn).inputPath(IDS),
                    target -> target.id("transformer").arn(queueArn).inputTransformer(transformer -> transformer
                            .inputPathsMap(Map.of("ids", IDS)).inputTemplate("{\"ids\":<ids>}"))));

            events.putEvents(request -> request.entries(entry -> entry.source(NAME).detailType("t")
                    .detail("{\"items\":[{\"id\":\"a\"},{\"id\":\"b\"}]}")));

            List<Message> messages = sqs.receiveMessage(
                    request -> request.queueUrl(queueUrl).maxNumberOfMessages(10)).messages();
            assertEquals(List.of("[\"a\",\"b\"]", "{\"ids\":[\"a\",\"b\"]}"),
                    messages.stream().map(Message::body).sorted().toList());
        }
    }
}
