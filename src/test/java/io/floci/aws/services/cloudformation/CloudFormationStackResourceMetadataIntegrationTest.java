package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import software.amazon.awssdk.services.cloudformation.model.ResourceSignalStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DescribeStackResource answers the {@code Metadata} of a resource, which cfn-init and cfn-get-metadata read on an
 * instance: https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_StackResourceDetail.html.
 */
@QuarkusTest
class CloudFormationStackResourceMetadataIntegrationTest {

    private static final String TEMPLATE = """
            {"Parameters": {"Level": {"Type": "String", "Default": "info"}},
             "Conditions": {"Never": {"Fn::Equals": ["a", "b"]}},
             "Resources": {
               "Other": {"Type": "AWS::SNS::Topic"},
               "Topic": {"Type": "AWS::SNS::Topic", "Metadata": {"AWS::CloudFormation::Init": {"config": {
                 "files": {"/etc/agent.json": {"content": {"Fn::Sub": "{\\"stack\\": \\"${AWS::StackName}\\", \\"level\\": \\"${Level}\\"}"},
                                               "mode": "000400"}},
                 "commands": {"one": {"command": {"Fn::Join": [" ", ["publish", {"Ref": "Other"}]]},
                                      "ignoreErrors": true,
                                      "cwd": {"Fn::If": ["Never", "/tmp", {"Ref": "AWS::NoValue"}]}}},
                 "secret": "{{resolve:secretsmanager:not-there}}"}}}%s}}}
            """;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-resource-metadata");

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void theFunctionsInItAreResolvedAndADynamicReferenceIsNot() {
        stack.create(TEMPLATE.formatted(""));

        JsonNode config = json.readTree(metadata("Topic")).path("AWS::CloudFormation::Init").path("config");
        assertEquals("{\"stack\": \"" + stack.name() + "\", \"level\": \"info\"}",
                config.path("files").path("/etc/agent.json").path("content").asString());
        assertEquals("000400", config.path("files").path("/etc/agent.json").path("mode").asString());
        JsonNode command = config.path("commands").path("one");
        assertEquals("publish " + stack.resources(stack.name()).get("Other"), command.path("command").asString());
        assertTrue(command.path("ignoreErrors").isBoolean());
        assertTrue(command.path("cwd").isMissingNode());
        assertEquals("{{resolve:secretsmanager:not-there}}", config.path("secret").asString());
        assertNull(metadata("Other"));
    }

    @Test
    void anUpdateOfItAloneArrivesAndAFailedOneDoesNot() {
        stack.create(TEMPLATE.formatted(""));
        String topic = stack.resources(stack.name()).get("Topic");

        stack.update(TEMPLATE.formatted("").replace("publish", "send"), "UPDATE_COMPLETE");
        assertTrue(metadata("Topic").contains("send arn:"), metadata("Topic"));
        assertEquals(topic, stack.resources(stack.name()).get("Topic"));

        // The queue comes after the topic and cannot be made, so the topic goes back.
        stack.update(TEMPLATE.formatted("""
                }, "Broken": {"Type": "AWS::SQS::Queue", "DependsOn": "Topic", "Properties": {"VisibilityTimeout": 99999999}
                """).replace("publish", "never"), "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(metadata("Topic").contains("send arn:"), metadata("Topic"));
    }

    @Test
    void itIsThereWhileTheResourceWaitsForItsSignal() throws InterruptedException {
        CloudFormationClient client = stack.client(CloudFormationClient.builder());
        Thread instance = Thread.ofVirtual().start(() -> {
            Instant end = Instant.now().plus(Duration.ofSeconds(30));
            while (Instant.now().isBefore(end)) {
                try {
                    boolean read = "{\"say\":\"ready\"}".equals(metadata("Ready"));
                    client.signalResource(request -> request.stackName(stack.name()).logicalResourceId("Ready")
                            .uniqueId("one").status(read ? ResourceSignalStatus.SUCCESS : ResourceSignalStatus.FAILURE));
                    return;
                } catch (CloudFormationException tooEarly) {
                    sleep();
                }
            }
        });

        stack.create("""
                {"Resources": {"Ready": {"Type": "AWS::CloudFormation::WaitCondition", "Metadata": {"say": "ready"},
                  "CreationPolicy": {"ResourceSignal": {"Count": 1, "Timeout": "PT1M"}}}}}
                """);
        instance.join();
    }

    private String metadata(String logicalId) {
        return stack.client(CloudFormationClient.builder()).describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId(logicalId)).stackResourceDetail().metadata();
    }

    private static void sleep() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
