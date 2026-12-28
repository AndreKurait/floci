package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;

import static io.floci.aws.testing.StepFunctionsExecutions.quote;
import static io.floci.aws.testing.StepFunctionsExecutions.startExecution;
import static io.floci.aws.testing.StepFunctionsExecutions.waitForTerminalState;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for the Step Functions ecs:runTask optimized service integration
 * ({@code arn:aws:states:::ecs:runTask} and {@code .sync}).
 *
 * <p>These assert the wiring that is deterministic regardless of the host: request
 * routing for both modes, PascalCase parameter parsing, PascalCase result shaping
 * ({@code Tasks}/{@code Failures}), parameter validation, and error propagation. The
 * happy-path container-execution {@code .sync} poll-to-STOPPED is exercised empirically
 * against a live emulator with Docker available (it is not asserted here, to keep the
 * unit suite independent of a container runtime / image registry).
 *
 * <p>That works because ECS runs in mock mode, so {@code RunTask} moves a task to RUNNING with no
 * container runtime behind it. Mock mode is the configured test default rather than something this
 * class turns on, which is why it needs no profile of its own.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StepFunctionsEcsRunTaskIntegrationTest {

    private static final String SFN_CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final String ECS_CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String ECS_TARGET_PREFIX = "AmazonEC2ContainerServiceV20141113.";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/test-role";
    private static final String CLUSTER = "sfn-ecs-cluster";
    private static final String TASK_FAMILY = "sfn-ecs-task";
    private static final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(0)
    void setup_clusterAndTaskDefinition() {
        ecs("CreateCluster", "{\"clusterName\":\"" + CLUSTER + "\"}").then().statusCode(200);
        ecs("RegisterTaskDefinition", """
                {
                    "family": "%s",
                    "containerDefinitions": [
                        { "name": "runner", "image": "floci-test/runner:latest", "memory": 128 }
                    ]
                }
                """.formatted(TASK_FAMILY)).then().statusCode(200);
    }

    @Test
    @Order(1)
    void runTask_returnsPascalCaseTasksEnvelope() throws Exception {
        String output = executeSfn("ecs-run", "arn:aws:states:::ecs:runTask", """
                {
                    "Cluster": "%s",
                    "TaskDefinition": "%s",
                    "LaunchType": "FARGATE"
                }
                """.formatted(CLUSTER, TASK_FAMILY));

        JsonNode result = mapper.readTree(output);
        // Optimized integration returns the RunTask response with PascalCase keys.
        assertTrue(result.has("Tasks"), "expected PascalCase Tasks: " + output);
        assertTrue(result.has("Failures"), "expected PascalCase Failures: " + output);
        assertEquals(1, result.path("Tasks").size());
        JsonNode task = result.path("Tasks").get(0);
        assertFalse(task.path("TaskArn").asString().isBlank(), "TaskArn should be populated");
        assertFalse(task.path("LastStatus").asString().isBlank(), "LastStatus should be populated");
        assertTrue(task.path("TaskDefinitionArn").asString().contains(TASK_FAMILY));
        // Casing bridge must not leak lowerCamelCase keys into the state output.
        assertTrue(task.path("taskArn").isMissingNode(), "lowerCamelCase keys must not leak");
    }

    /** The task ECS describes has the settings and the override the state's parameters give it. */
    @Test
    @Order(2)
    void runTask_runsTheTaskWithTheSettingsAndTheOverrideOfItsParameters() throws Exception {
        String output = executeSfn("ecs-settings", "arn:aws:states:::ecs:runTask", """
                {
                    "Cluster": "%s",
                    "TaskDefinition": "%s",
                    "CapacityProviderStrategy": [{"CapacityProvider": "FARGATE_SPOT", "Weight": 1}],
                    "EnableExecuteCommand": true,
                    "Overrides": {
                        "Cpu": "512",
                        "Memory": "1024",
                        "TaskRoleArn": "%s"
                    }
                }
                """.formatted(CLUSTER, TASK_FAMILY, ROLE_ARN));

        String taskArn = mapper.readTree(output).path("Tasks").path(0).path("TaskArn").asString();
        ecs("DescribeTasks", "{\"cluster\":\"" + CLUSTER + "\",\"tasks\":[\"" + taskArn + "\"]}").then()
                .statusCode(200)
                .body("tasks[0].capacityProviderName", equalTo("FARGATE_SPOT"))
                .body("tasks[0].enableExecuteCommand", equalTo(true))
                .body("tasks[0].cpu", equalTo("512"))
                .body("tasks[0].memory", equalTo("1024"))
                .body("tasks[0].overrides.taskRoleArn", equalTo(ROLE_ARN));
    }

    @Test
    @Order(3)
    void runTask_missingTaskDefinition_failsState() throws Exception {
        String definition = buildDefinition("arn:aws:states:::ecs:runTask", """
                { "Cluster": "%s" }
                """.formatted(CLUSTER));
        String execArn = startExecution(createStateMachine("ecs-no-taskdef", definition), "{}");

        Response failed = waitForFailedExecution(execArn);
        assertEquals("States.TaskFailed", failed.jsonPath().getString("error"));
    }

    @Test
    @Order(4)
    void runTaskSync_unknownTaskDefinition_propagatesEcsError() throws Exception {
        String definition = buildDefinition("arn:aws:states:::ecs:runTask.sync", """
                {
                    "Cluster": "%s",
                    "TaskDefinition": "does-not-exist-family"
                }
                """.formatted(CLUSTER));
        String execArn = startExecution(createStateMachine("ecs-sync-unknown-taskdef", definition), "{}");

        // .sync dispatch reaches EcsService.runTask, which rejects the unknown task
        // definition; the error is surfaced as a State failure rather than hanging.
        Response failed = waitForFailedExecution(execArn);
        String error = failed.jsonPath().getString("error");
        assertNotNull(error);
        assertTrue(error.startsWith("ECS."), "expected an ECS.* error, got: " + error);
    }

    // ── Helpers ─────────────────────────────────────────────────────────────────

    private static Response ecs(String action, String body) {
        return given()
                .header("X-Amz-Target", ECS_TARGET_PREFIX + action)
                .contentType(ECS_CONTENT_TYPE)
                .body(body)
                .when()
                .post("/");
    }

    private String executeSfn(String nameSuffix, String resource, String parameters) throws Exception {
        String definition = buildDefinition(resource, parameters);
        String smArn = createStateMachine(nameSuffix, definition);
        String execArn = startExecution(smArn, "{}");
        return waitForExecution(execArn);
    }

    private String buildDefinition(String resource, String parameters) {
        return """
                {
                    "StartAt": "Run",
                    "States": {
                        "Run": {
                            "Type": "Task",
                            "Resource": "%s",
                            "Parameters": %s,
                            "End": true
                        }
                    }
                }
                """.formatted(resource, parameters.strip());
    }

    private String createStateMachine(String name, String definition) {
        Response resp = given()
                .header("X-Amz-Target", "AWSStepFunctions.CreateStateMachine")
                .contentType(SFN_CONTENT_TYPE)
                .body("""
                        {
                            "name": "%s",
                            "definition": %s,
                            "roleArn": "%s"
                        }
                        """.formatted(name + "-" + System.currentTimeMillis(), quote(definition), ROLE_ARN))
                .when()
                .post("/");
        resp.then().statusCode(200);
        return resp.jsonPath().getString("stateMachineArn");
    }

    private String waitForExecution(String execArn) {
        Response resp = waitForTerminalState(execArn, Duration.ofSeconds(8));
        String status = resp.jsonPath().getString("status");
        assertEquals("SUCCEEDED", status, "Execution " + status + ": " + resp.body().asString());
        return resp.jsonPath().getString("output");
    }

    private Response waitForFailedExecution(String execArn) {
        Response resp = waitForTerminalState(execArn, Duration.ofSeconds(8));
        assertEquals("FAILED", resp.jsonPath().getString("status"),
                "Execution should have failed but succeeded: " + resp.body().asString());
        return resp;
    }
}
