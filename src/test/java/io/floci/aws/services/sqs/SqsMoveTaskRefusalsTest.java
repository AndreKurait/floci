package io.floci.aws.services.sqs;

import io.floci.aws.core.common.RegionResolver;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static io.floci.aws.testing.SqsRedrivePolicies.storedRedrivePolicy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** How a message move task's request is refused, in the words of AWS's recordings. */
class SqsMoveTaskRefusalsTest {

    private static final String REGION = "us-west-2";
    private static final String NO_SOURCE = "The resource that you specified for the SourceArn parameter doesn't exist.";
    private static final String NO_DESTINATION =
            "The resource that you specified for the DestinationArn parameter doesn't exist.";
    private static final String FORMAT = ": arn:<partition>:<service>:<region>:<account-id>:<resource-id>";

    private final SqsService sqs = new SqsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
            new InMemoryStorage<>(), 30, 1048576, "http://floci.test:4566",
            new RegionResolver(REGION, "000000000000"));
    private final String deadLetters = queue("dead-letters", Map.of());
    private final String orders =
            queue("orders", Map.of("RedrivePolicy", storedRedrivePolicy(arn("dead-letters"), 2)));

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:sqs:us-west-2:000000000000:none", "arn:aws:sqs:us-west-2:000000000000:",
            "arn:aws:sqs:us-west-2:not-an-account-id:dead-letters", "arn:aws:sqs:eu-west-1:000000000000:dead-letters"})
    void aQueueThatIsNotThereIsNoResource(String arn) {
        assertRefused("ResourceNotFoundException", 404, NO_SOURCE, () -> start(arn, null));
        assertRefused("ResourceNotFoundException", 404, NO_SOURCE, () -> sqs.listMessageMoveTasks(arn, REGION));
        assertRefused("ResourceNotFoundException", 404, NO_DESTINATION, () -> start(deadLetters, arn));
    }

    @ParameterizedTest
    @ValueSource(strings = {"dead-letters", "arn:aws:sns:us-west-2:000000000000:dead-letters"})
    void whatIsNoQueuesArnIsAnsweredWithTheFormat(String arn) {
        assertRefused("InvalidParameterValue", "You must use this format to specify the SourceArn" + FORMAT,
                () -> start(arn, null));
        assertRefused("InvalidParameterValue", "You must use this format to specify the DestinationArn" + FORMAT,
                () -> start(deadLetters, arn));
    }

    @Test
    void onlyADeadLetterQueueCanBeTheSource() {
        assertRefused("InvalidParameterValue", "Source queue must be configured as a Dead Letter Queue.",
                () -> start(orders, null));
        assertEquals(List.of(), sqs.listMessageMoveTasks(orders, REGION));
    }

    @Test
    void aTaskThatEndedCannotBeCancelled() {
        String task = start(deadLetters, orders);
        await().atMost(10, TimeUnit.SECONDS).until(() ->
                "COMPLETED".equals(sqs.listMessageMoveTasks(deadLetters, REGION).getFirst().status()));

        assertRefused("InvalidParameterValue", "Only active tasks can be cancelled.",
                () -> sqs.cancelMessageMoveTask(task, REGION));
    }

    private String start(String source, String destination) {
        return sqs.startMessageMoveTask(source, destination, 0, REGION);
    }

    private String queue(String name, Map<String, String> attributes) {
        sqs.createQueue(name, attributes, REGION);
        return arn(name);
    }

    private static String arn(String name) {
        return "arn:aws:sqs:" + REGION + ":000000000000:" + name;
    }
}
