package io.floci.aws.services.ec2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.codedeploy.CodeDeployAgentCommands;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.http.SdkHttpFullRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpResponse;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The secure CodeDeploy agent endpoint ({@code codedeploy-commands-secure}, the agent's {@code enable_auth_policy}
 * mode) under IAM enforcement: wire compatibility, the IAM decision on its own actions, and the binding of each call to
 * the instance whose instance-profile credential signed it. Uses real IMDS issuance and the SDK signer, with global
 * signature validation disabled. Agent execution is covered separately.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CodeDeploySecureAgentIntegrationTest extends CodeDeployAgentContract {
    private static final String ACCOUNT = "444444444444";
    private static final String SECURE = "codedeploy-commands-secure";
    private static final String SECURE_TARGET = "CodeDeployCommandService.";
    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();

    @Override
    String account() {
        return ACCOUNT;
    }

    @Override
    String service() {
        return SECURE;
    }

    @Override
    String target() {
        return SECURE_TARGET;
    }

    @Override
    int accountKeyRefusal() {
        return 400;
    }

    @BeforeAll
    static void configureContentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void theSecureAgentCanFetchASignedSpecificationAcknowledgeAndCompleteItsCommand() throws Exception {
        Agent agent = allowedAgent();
        Work work = work(REGION, agent.arn(), "DownloadBundle");

        JsonNode poll = json(200, poll(agent));
        assertEquals("DownloadBundle", poll.at("/HostCommand/CommandName").asString());
        assertEquals(work.deployment(), poll.at("/HostCommand/DeploymentExecutionId").asString());
        String command = poll.at("/HostCommand/HostCommandIdentifier").asString();
        JsonNode specification = json(200, call(agent, "GetDeploymentSpecification",
                Map.of("HostIdentifier", agent.arn(), "DeploymentExecutionId", work.deployment())));
        assertEquals("PKCS7/JSON", specification.at("/DeploymentSpecification/GenericEnvelope/Format").asString());
        assertTrue(specification.at("/DeploymentSpecification/GenericEnvelope/Payload").asString()
                .contains("BEGIN PKCS7"));
        assertEquals("InProgress", json(200, call(agent, "PutHostCommandAcknowledgement",
                Map.of("HostCommandIdentifier", command))).path("CommandStatus").asString());
        assertEquals("InProgress", json(200, call(agent, "PostHostCommandUpdate",
                Map.of("HostCommandIdentifier", command))).path("CommandStatus").asString());
        assertFalse(work.ticket().result().toCompletableFuture().isDone());

        Map<String, Object> completion = Map.of("HostCommandIdentifier", command, "CommandStatus", "Succeeded",
                "Diagnostics", Map.of("Format", "JSON", "Payload", "{\"error_code\":0}"));
        assertStatus(200, call(agent, "PutHostCommandComplete", completion));
        assertStatus(200, call(agent, "PutHostCommandComplete", completion));
        assertEquals(new CodeDeployAgentCommands.Result("Succeeded", "{\"error_code\":0}"),
                work.ticket().result().toCompletableFuture().join());
    }

    @Test
    void theRpcFacadeKeepsAgentEnvelopesAsStringsAndCompletionHasNoBody() throws Exception {
        Agent agent = allowedAgent();
        Work work = work(REGION, agent.arn(), "Install");

        JsonNode poll = CBOR.readTree(rpc(agent, "PollHostCommand", Map.of("HostIdentifier", agent.arn())));
        String command = poll.at("/HostCommand/HostCommandIdentifier").textValue();
        assertEquals("Install", poll.at("/HostCommand/CommandName").textValue());
        JsonNode specification = CBOR.readTree(rpc(agent, "GetDeploymentSpecification",
                Map.of("HostIdentifier", agent.arn(), "DeploymentExecutionId", work.deployment())));
        JsonNode envelope = specification.at("/DeploymentSpecification/GenericEnvelope");
        assertEquals("PKCS7/JSON", envelope.path("Format").textValue());
        assertTrue(envelope.path("Payload").isString());
        assertTrue(envelope.path("Payload").textValue().contains("BEGIN PKCS7"));
        assertEquals("InProgress", CBOR.readTree(rpc(agent, "PutHostCommandAcknowledgement",
                Map.of("HostCommandIdentifier", command))).path("CommandStatus").textValue());
        assertEquals("InProgress", CBOR.readTree(rpc(agent, "PostHostCommandUpdate",
                Map.of("HostCommandIdentifier", command, "EstimatedCompletionTime", "2026-02-19T12:00:00Z")))
                .path("CommandStatus").textValue());
        assertEquals(0, rpc(agent, "PutHostCommandComplete",
                Map.of("HostCommandIdentifier", command, "CommandStatus", "Succeeded",
                        "Diagnostics", Map.of("Format", "JSON", "Payload", "{\"error_code\":0}"))).length);
        assertEquals(new CodeDeployAgentCommands.Result("Succeeded", "{\"error_code\":0}"),
                work.ticket().result().toCompletableFuture().join());
    }

    @Test
    void publicCodeDeployPermissionsCannotBeUsedForTheAgentApiEvenWithAMisleadingSigningScope() {
        String key = user("codedeploy:*");
        given().header("Authorization", auth(key, REGION, "codedeploy"))
                .header("X-Amz-Target", SECURE_TARGET + "PollHostCommand").contentType("application/x-amz-json-1.1")
                .body(Map.of("HostIdentifier", "host")).post("/").then()
                .statusCode(400).body("__type", equalTo("AccessDeniedException"))
                .body(containsString(SECURE + ":PollHostCommand"));
    }

    @Test
    void agentPermissionsDoNotGrantPublicDeploymentManagement() throws Exception {
        Agent agent = allowedAgent();
        HttpResponse<String> list = signed(agent.credentials(), REGION, SECURE, "CodeDeploy_20141006.ListApplications",
                Map.of(), Clock.systemUTC());
        assertStatus(400, list);
        assertTrue(list.body().contains("AccessDeniedException") && list.body().contains("codedeploy:ListApplications"),
                list.body());
        HttpResponse<String> create = call(agent, "CreateApplication", Map.of("applicationName", "unexpected"));
        assertStatus(400, create);
        assertTrue(create.body().contains("UnknownOperationException"), create.body());
    }

    @Test
    void invalidDiagnosticsCannotAcknowledgeOrCompleteAHostCommand() throws Exception {
        Agent agent = allowedAgent();
        Work work = work(REGION, agent.arn(), "Install");
        String command = json(200, poll(agent))
                .at("/HostCommand/HostCommandIdentifier").asString();
        HttpResponse<String> oversized = call(agent, "PutHostCommandAcknowledgement",
                Map.of("HostCommandIdentifier", command, "Diagnostics",
                        Map.of("Format", "JSON", "Payload", "x".repeat(8193))));
        assertStatus(400, oversized);
        assertTrue(oversized.body().contains("ValidationException"), oversized.body());
        assertFalse(work.ticket().accepted().toCompletableFuture().isDone());
        HttpResponse<String> misspelled = call(agent, "PollHostCommand", Map.of("hostIdentifier", agent.arn()));
        assertStatus(400, misspelled);
        assertTrue(misspelled.body().contains("ValidationException"), misspelled.body());
        HttpResponse<String> unacknowledged = call(agent, "PutHostCommandComplete",
                Map.of("HostCommandIdentifier", command, "CommandStatus", "Succeeded"));
        assertStatus(400, unacknowledged);
        assertTrue(unacknowledged.body().contains("InvalidHostCommandIdentifierException"), unacknowledged.body());
        assertFalse(work.ticket().result().toCompletableFuture().isDone());
    }

    private String user(String action) {
        String name = "agent-protocol-" + UUID.randomUUID().toString().substring(0, 8);
        String key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                auth(ACCOUNT, "iam"), name).accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), name, "agent",
                policy(statement("Allow", action, "*")));
        return key;
    }

    private byte[] rpc(Agent agent, String operation, Map<String, Object> input) throws Exception {
        HttpResponse<byte[]> response = signed(agent.credentials(), REGION, SECURE, Clock.systemUTC(),
                SdkHttpFullRequest.builder()
                        .uri(endpoint.resolve("/service/CodeDeployCommandService/operation/" + operation))
                        .putHeader("Content-Type", "application/cbor").putHeader("smithy-protocol", "rpc-v2-cbor"),
                CBOR.writeValueAsBytes(input), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, response.statusCode(), new String(response.body()));
        return response.body();
    }

    private JsonNode json(int expected, HttpResponse<String> response) throws Exception {
        assertStatus(expected, response);
        return mapper.readTree(response.body());
    }
}
