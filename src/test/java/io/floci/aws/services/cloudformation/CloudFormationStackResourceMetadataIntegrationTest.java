package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import software.amazon.awssdk.services.cloudformation.model.ResourceSignalStatus;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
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

    /** AWS's WordPress_Multi_AZ sample reads its database's endpoint so, and names it nowhere else. */
    @Test
    void aResourceOnlyTheMetadataReadsIsMadeBeforeAndItsNewValueArrives() {
        String template = """
                {"Resources": {
                  "Reader": {"Type": "AWS::SNS::Topic", "Metadata": {"queue": {"Fn::GetAtt": ["Read", "Arn"]}}},
                  "Read": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "%s"}}}}
                """;
        stack.create(template.formatted(stack.name() + "-one"));
        assertTrue(metadata("Reader").endsWith(":" + stack.name() + "-one\"}"), metadata("Reader"));
        String topic = stack.resources(stack.name()).get("Reader");

        CloudFormationClient client = stack.client(CloudFormationClient.builder());
        client.createChangeSet(request -> request.stackName(stack.name()).changeSetName("two")
                .templateBody(template.formatted(stack.name() + "-two")));
        client.waiter().waitUntilChangeSetCreateComplete(request -> request.stackName(stack.name())
                .changeSetName("two"));
        assertEquals(Set.of("Reader", "Read"), client.describeChangeSet(request -> request.stackName(stack.name())
                        .changeSetName("two")).changes().stream()
                .map(change -> change.resourceChange().logicalResourceId()).collect(Collectors.toSet()));

        stack.update(template.formatted(stack.name() + "-two"), "UPDATE_COMPLETE");
        assertTrue(metadata("Reader").endsWith(":" + stack.name() + "-two\"}"), metadata("Reader"));
        assertEquals(topic, stack.resources(stack.name()).get("Reader"));
    }

    /** In Properties it is refused; that it is here, too, no source of AWS says. */
    @Test
    void itMayReadAResourceThatItsConditionLeavesOut() {
        stack.create("""
                {"Conditions": {"Never": {"Fn::Equals": ["a", "b"]}},
                 "Resources": {
                  "Reader": {"Type": "AWS::SNS::Topic", "Metadata": {"queue": {"Ref": "Left"}}},
                  "Left": {"Type": "AWS::SQS::Queue", "Condition": "Never"}}}
                """);

        assertEquals("{\"queue\":\"Left\"}", metadata("Reader"));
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

    /** The request as cfn-init and cfn-signal of aws-cfn-bootstrap 2.0 make it, and what they read of the answer. */
    @Test
    void theInstanceToolsGetJson() {
        stack.create(TEMPLATE.formatted(""));

        JsonNode detail = json.readTree(tool("DescribeStackResource", "Topic").then().statusCode(200)
                        .contentType("application/json").extract().asString())
                .path("DescribeStackResourceResponse").path("DescribeStackResourceResult").path("StackResourceDetail");
        assertEquals(metadata("Topic"), detail.path("Metadata").asString());
        assertEquals("AWS::SNS::Topic", detail.path("ResourceType").asString());
        assertEquals("CREATE_COMPLETE", detail.path("ResourceStatus").asString());
        assertTrue(detail.path("LastUpdatedTimestamp").isNumber(), detail.toString());
        assertEquals(detail("Topic").lastUpdatedTimestamp().toEpochMilli() / 1000.0,
                detail.path("LastUpdatedTimestamp").asDouble());

        for (String action : new String[] {"DescribeStackResource", "SignalResource"}) {
            JsonNode error = json.readTree(tool(action, "Nothing").then().statusCode(400)
                    .contentType("application/json").extract().asString()).path("Error");
            assertEquals("ValidationError", error.path("Code").asString());
            assertEquals("Sender", error.path("Type").asString());
            assertTrue(error.path("Message").asString().contains("Nothing"), error.toString());
        }
    }

    private Response tool(String action, String logicalId) {
        return given().header("Authorization", auth("test", "cloudformation")).accept("application/json")
                .queryParam("Action", action).queryParam("ContentType", "JSON").queryParam("Version", "2010-05-15")
                .queryParam("StackName", stack.name()).queryParam("LogicalResourceId", logicalId)
                .queryParam("UniqueId", "i-1").queryParam("Status", "SUCCESS").get("/");
    }

    private String metadata(String logicalId) {
        return detail(logicalId).metadata();
    }

    private StackResourceDetail detail(String logicalId) {
        return stack.client(CloudFormationClient.builder()).describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId(logicalId)).stackResourceDetail();
    }

    private static void sleep() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
