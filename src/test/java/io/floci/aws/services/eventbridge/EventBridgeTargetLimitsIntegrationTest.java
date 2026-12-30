package io.floci.aws.services.eventbridge;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.InputTransformer;
import software.amazon.awssdk.services.eventbridge.model.Target;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class EventBridgeTargetLimitsIntegrationTest {

    private static final String RULE = "eb-target-limits";
    private static final String QUEUE_ARN = "arn:aws:sqs:us-east-1:000000000000:eb-target-limits.fifo";

    private EventBridgeClient events;

    @BeforeEach
    void createRule() {
        events = AwsTestClients.create(EventBridgeClient.builder(), "test", Region.US_EAST_1);
        events.putRule(request -> request.name(RULE).eventPattern("{\"source\":[\"eb-target-limits\"]}"));
    }

    @AfterEach
    void close() {
        events.close();
    }

    @Test
    void aTextLongerThanTheApiTakesIsRefused() {
        assertTooLong("arn", 1600, (target, value) -> target.arn(value));
        assertTooLong("input", 8192, (target, value) -> target.input(value));
        assertTooLong("inputPath", 256, (target, value) -> target.inputPath(value));
        assertTooLong("sqsParameters.messageGroupId", 100,
                (target, value) -> target.sqsParameters(parameters -> parameters.messageGroupId(value)));
    }

    @Test
    void aTargetAtTheLimitsIsStored() {
        List<Target> targets = List.of(
                Target.builder().id("input").arn(QUEUE_ARN).input("\"" + "x".repeat(8190) + "\"")
                        .sqsParameters(parameters -> parameters.messageGroupId("g".repeat(100))).build(),
                Target.builder().id("path").arn(QUEUE_ARN).inputPath("$.detail." + "p".repeat(247)).build(),
                Target.builder().id("transformer").arn(QUEUE_ARN).inputTransformer(transformer(
                        paths(100), "\"" + "x".repeat(8190) + "\"")).build());

        events.putTargets(request -> request.rule(RULE).targets(targets));

        assertEquals(targets, events.listTargetsByRule(request -> request.rule(RULE)).targets());
        events.removeTargets(request -> request.rule(RULE).ids("input", "path", "transformer"));
    }

    @Test
    void aTransformerOverTheLimitsIsRefused() {
        String template = "\"" + "x".repeat(8191) + "\"";
        assertEquals("2 validation errors detected: Value '{order.id=$.detail.order.id}' at "
                        + "'targets.1.member.inputTransformer.inputPathsMap' failed to satisfy constraint: "
                        + "Map keys must satisfy constraint: [Member must have length less than or equal to 256, "
                        + "Member must have length greater than or equal to 1, "
                        + "Member must satisfy regular expression pattern: [A-Za-z0-9\\_\\-]+]; Value '" + template
                        + "' at 'targets.1.member.inputTransformer.inputTemplate' failed to satisfy constraint: "
                        + "Member must have length less than or equal to 8192",
                refusal(target -> target.inputTransformer(
                        transformer(Map.of("order.id", "$.detail.order.id"), template))));
        String path = "$." + "p".repeat(255);
        assertEquals("1 validation error detected: Value '{v=" + path + "}' at "
                        + "'targets.1.member.inputTransformer.inputPathsMap' failed to satisfy constraint: Map value "
                        + "must satisfy constraint: [Member must have length less than or equal to 256, "
                        + "Member must have length greater than or equal to 0]",
                refusal(target -> target.inputTransformer(transformer(Map.of("v", path), "<v>"))));
        String message = refusal(target -> target.inputTransformer(transformer(paths(101), "<v1>")));
        assertTrue(message.startsWith("1 validation error detected: Value '{v"), message);
        assertTrue(message.endsWith("}' at 'targets.1.member.inputTransformer.inputPathsMap' failed to satisfy "
                + "constraint: Member must have length less than or equal to 100"), message);
    }

    @Test
    void aSettingOutsideTheModelIsRefused() {
        assertEquals("2 validation errors detected: Value null at 'targets.1.member.ecsParameters.taskDefinitionArn' "
                        + "failed to satisfy constraint: Member must not be null; Value 'fargate' at "
                        + "'targets.1.member.ecsParameters.launchType' failed to satisfy constraint: "
                        + "Member must satisfy enum value set: [FARGATE, EXTERNAL, EC2]",
                refusal(target -> target.ecsParameters(parameters -> parameters.launchType("fargate"))));
    }

    private void assertTooLong(String member, int limit, Member setter) {
        String value = "x".repeat(limit + 1);
        assertEquals("1 validation error detected: Value '" + value + "' at 'targets.1.member." + member
                + "' failed to satisfy constraint: Member must have length less than or equal to " + limit,
                refusal(target -> setter.set(target, value)));
    }

    private String refusal(Consumer<Target.Builder> members) {
        Target.Builder target = Target.builder().id("refused").arn(QUEUE_ARN);
        members.accept(target);
        AwsServiceException refused = AwsSdkErrors.assertAwsError("ValidationException", 400,
                () -> events.putTargets(request -> request.rule(RULE).targets(target.build())));
        assertEquals(List.of(), events.listTargetsByRule(request -> request.rule(RULE)).targets());
        return refused.awsErrorDetails().errorMessage();
    }

    private static InputTransformer transformer(Map<String, String> paths, String template) {
        return InputTransformer.builder().inputPathsMap(paths).inputTemplate(template).build();
    }

    private static Map<String, String> paths(int count) {
        return IntStream.range(0, count).boxed().collect(Collectors.toMap(i -> "v" + i, i -> "$.detail"));
    }

    private interface Member {
        void set(Target.Builder target, String value);
    }
}
