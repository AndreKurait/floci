package io.floci.aws.services.ssm;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A command that was sent with an S3 bucket tells where its output lies: at the place the node's agent wrote it to. The
 * replies here are those of amazon-ssm-agent 3.3.5700.0.
 */
@QuarkusTest
class SsmCommandOutputUrlsIntegrationTest {

    private static final String NODE = "i-0fedcba9876543210";
    private static final String TWO_STEPS = """
            {"schemaVersion": "2.2", "mainSteps": [
              {"action": "aws:runShellScript", "name": "First", "inputs": {"runCommand": ["echo one"]}},
              {"action": "aws:runShellScript", "name": "Second", "inputs": {"runCommand": ["echo two"]}}]}
            """;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void registerNode() throws Exception {
        ssm("UpdateInstanceInformation", Map.of("InstanceId", NODE, "AgentName", "amazon-ssm-agent",
                "AgentVersion", "3.3.5700.0", "PlatformType", "Linux"));
    }

    @Test
    void aCommandWithABucketNamesTheObjectsOfItsOneStep() throws Exception {
        String command = send(Map.of("InstanceIds", new String[]{NODE}, "DocumentName", "AWS-RunShellScript",
                "Parameters", Map.of("commands", new String[]{"echo one"}),
                "OutputS3BucketName", "outputs", "OutputS3KeyPrefix", "of/commands"));
        String folder = "of/commands/" + command + "/" + NODE + "/awsrunShellScript";
        reply(Map.of("aws:runShellScript", result("outputs", folder, "")));

        String url = "https://s3.us-east-1.amazonaws.com/outputs/" + folder + "/0.awsrunShellScript/";
        assertUrls(url, ssm("GetCommandInvocation", Map.of("CommandId", command, "InstanceId", NODE)));
        JsonNode listed = listed(command);
        assertUrls(url, listed);
        assertUrls(url, listed.path("CommandPlugins").path(0));
    }

    @Test
    void aCommandOfTwoStepsNamesTheObjectsOfEachStepAndNoneForTheWhole() throws Exception {
        ssm("CreateDocument", Map.of("Name", "two-steps", "DocumentType", "Command", "Content", TWO_STEPS));
        String command = send(Map.of("InstanceIds", new String[]{NODE}, "DocumentName", "two-steps",
                "OutputS3BucketName", "outputs"));
        String folder = command + "/" + NODE + "/awsrunShellScript";
        reply(Map.of("First", result("outputs", folder, "First"), "Second", result("outputs", folder, "Second")));

        String url = "https://s3.us-east-1.amazonaws.com/outputs/" + folder + "/Second/";
        assertUrls(url, ssm("GetCommandInvocation",
                Map.of("CommandId", command, "InstanceId", NODE, "PluginName", "Second")));
        assertUrls("", listed(command));
        assertUrls(url, listed(command).path("CommandPlugins").path(1));
    }

    @Test
    void aCommandWithoutABucketNamesNoObject() throws Exception {
        String command = send(Map.of("InstanceIds", new String[]{NODE}, "DocumentName", "AWS-RunShellScript",
                "Parameters", Map.of("commands", new String[]{"echo one"})));
        assertUrls("", ssm("GetCommandInvocation", Map.of("CommandId", command, "InstanceId", NODE)));
        reply(Map.of("aws:runShellScript", result("", "", "")));
        assertUrls("", ssm("GetCommandInvocation", Map.of("CommandId", command, "InstanceId", NODE)));
        assertUrls("", listed(command));
    }

    private static void assertUrls(String folder, JsonNode answer) {
        assertEquals(folder.isEmpty() ? "" : folder + "stdout", answer.path("StandardOutputUrl").asString(),
                answer.toString());
        assertEquals(folder.isEmpty() ? "" : folder + "stderr", answer.path("StandardErrorUrl").asString(),
                answer.toString());
    }

    private static JsonNode listed(String command) throws Exception {
        return ssm("ListCommandInvocations", Map.of("CommandId", command, "Details", true))
                .path("CommandInvocations").path(0);
    }

    private static String send(Map<String, Object> request) throws Exception {
        return ssm("SendCommand", request).path("Command").path("CommandId").asString();
    }

    private static Map<String, Object> result(String bucket, String folder, String step) {
        return Map.of("status", "Success", "code", 0, "name", "aws:runShellScript", "standardOutput", "one\n",
                "outputS3BucketName", bucket, "outputS3KeyPrefix", folder, "stepName", step);
    }

    /** The node takes its next command and says how it went. */
    private static void reply(Map<String, Object> results) throws Exception {
        JsonNode next = agent("GetMessages", Map.of("Destination", NODE, "VisibilityTimeoutInSeconds", 30,
                "MessagesRequestId", UUID.randomUUID().toString()));
        String message = next.path("Messages").path(0).path("MessageId").asString();
        agent("SendReply", Map.of("MessageId", message, "Payload", JacksonConfig.jsonMapper().writeValueAsString(
                Map.of("documentStatus", "Success", "runtimeStatus", results))));
    }

    private static JsonNode agent(String action, Map<String, Object> request) throws Exception {
        return call("EC2WindowsMessageDeliveryService", action, request);
    }

    private static JsonNode ssm(String action, Map<String, Object> request) throws Exception {
        return call("AmazonSSM", action, request);
    }

    private static JsonNode call(String target, String action, Map<String, Object> request) throws Exception {
        String body = JacksonConfig.jsonMapper().writeValueAsString(request);
        return RestAssuredJsonUtils.awsActionJson(target, action, body);
    }
}
