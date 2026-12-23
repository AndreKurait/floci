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
import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.testing.StepFunctionsExecutions.describeExecution;
import static io.floci.aws.testing.StepFunctionsExecutions.quote;
import static io.floci.aws.testing.StepFunctionsExecutions.startExecution;
import static io.floci.aws.testing.StepFunctionsExecutions.waitForTerminalState;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The child executions of a Distributed Map run are found by DescribeExecution, GetExecutionHistory, ListExecutions
 * with a {@code mapRunArn} and StopExecution, and read their own state machine from the Context Object. The AWS
 * guide for Distributed Map describes each child as a workflow execution of its own, and the ListExecutions
 * reference describes the {@code mapRunArn} filter and the {@code mapRunArn} and {@code itemCount} of what it
 * returns. A child of an Express child workflow is listed and described too, and has no history and cannot be
 * stopped. A child belongs to the account and Region of its Map run.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StepFunctionsMapRunChildExecutionsIntegrationTest {

    private static final String SFN_CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/test-role";
    private static final String PARENT = "child-executions-parent";
    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "eu-west-1";
    private static final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private static String stateMachineArn;
    private static String parentExecutionArn;
    private static String mapRunArn;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(0)
    void setup_runsADistributedMapOverThreeItems() throws Exception {
        stateMachineArn = createStateMachine(PARENT, mapDefinition("STANDARD", "", """
                {"Echo": {"Type": "Pass", "End": true,
                  "Output": {"n": "{% $states.input.n %}", "machine": "{% $states.context.StateMachine %}"}}}
                """, "Echo"));

        parentExecutionArn = startExecution(stateMachineArn, "{}");
        Response parent = waitForTerminalState(parentExecutionArn);
        assertEquals("SUCCEEDED", parent.jsonPath().getString("status"),
                "cause: " + parent.jsonPath().getString("cause"));
        mapRunArn = mapRunArnFromHistory(parentExecutionArn);
        assertTrue(mapRunArn.contains(":mapRun:" + PARENT + "/Fan:"), "unexpected map run: " + mapRunArn);
    }

    @Test
    @Order(1)
    void listExecutionsWithAMapRunArnReturnsOneChildPerItem() throws Exception {
        List<JsonNode> children = children(listExecutions("{\"mapRunArn\": \"" + mapRunArn + "\"}"));

        assertEquals(3, children.size());
        for (JsonNode child : children) {
            assertEquals(mapRunArn, child.path("mapRunArn").asString());
            assertEquals(1, child.path("itemCount").asInt());
            assertEquals("SUCCEEDED", child.path("status").asString());
            assertTrue(child.path("executionArn").asString().contains(":execution:" + PARENT + "/Fan:"),
                    "unexpected child ARN: " + child.path("executionArn"));
            assertTrue(child.path("stateMachineArn").asString().endsWith(":stateMachine:" + PARENT + "/Fan"),
                    "unexpected child state machine: " + child.path("stateMachineArn"));
            assertTrue(child.has("stopDate"));
        }
    }

    @Test
    @Order(2)
    void describeExecutionFindsAChildWithItsOwnIdentityAndOutput() throws Exception {
        JsonNode listed = children(listExecutions("{\"mapRunArn\": \"" + mapRunArn + "\"}")).get(0);

        Response response = describeExecution(listed.path("executionArn").asString());

        assertEquals(listed.path("executionArn").asString(), response.jsonPath().getString("executionArn"));
        assertEquals(listed.path("stateMachineArn").asString(), response.jsonPath().getString("stateMachineArn"));
        assertEquals(listed.path("name").asString(), response.jsonPath().getString("name"));
        assertEquals(mapRunArn, response.jsonPath().getString("mapRunArn"));
        assertEquals("SUCCEEDED", response.jsonPath().getString("status"));
        assertNotNull(response.jsonPath().getString("input"));
        assertNotNull(response.jsonPath().getString("output"));
        assertNull(response.jsonPath().get("itemCount"));
        assertTrue(response.jsonPath().getDouble("stopDate") >= response.jsonPath().getDouble("startDate"));
    }

    @Test
    @Order(3)
    void aChildReadsItsOwnStateMachineFromTheContextObject() throws Exception {
        for (JsonNode listed : children(listExecutions("{\"mapRunArn\": \"" + mapRunArn + "\"}"))) {
            Response response = describeExecution(listed.path("executionArn").asString());
            JsonNode machine = mapper.readTree(response.jsonPath().getString("output")).path("machine");

            assertEquals(listed.path("stateMachineArn").asString(), machine.path("Id").asString());
            assertEquals(PARENT + "/Fan", machine.path("Name").asString());
            assertNotEquals(stateMachineArn, machine.path("Id").asString());
        }
    }

    @Test
    @Order(4)
    void theParentKeepsItsOwnStateMachineAndItsHistoryHasNoChildEvents() throws Exception {
        Response parent = describeExecution(parentExecutionArn);
        assertEquals(stateMachineArn, parent.jsonPath().getString("stateMachineArn"));
        assertNull(parent.jsonPath().get("mapRunArn"));

        long started = 0;
        for (JsonNode event : history(parentExecutionArn)) {
            if ("ExecutionStarted".equals(event.path("type").asString())) {
                started++;
            }
        }
        assertEquals(1, started);
    }

    @Test
    @Order(5)
    void getExecutionHistoryOfAChildRunsFromItsStartToItsEnd() throws Exception {
        String childArn = children(listExecutions("{\"mapRunArn\": \"" + mapRunArn + "\"}"))
                .get(0).path("executionArn").asString();

        List<JsonNode> events = history(childArn);

        assertEquals("ExecutionStarted", events.get(0).path("type").asString());
        assertEquals("ExecutionSucceeded", events.get(events.size() - 1).path("type").asString());
        assertTrue(events.stream().anyMatch(event -> "PassStateEntered".equals(event.path("type").asString())));
        for (int i = 0; i < events.size(); i++) {
            assertEquals(i + 1, events.get(i).path("id").asInt());
        }
    }

    @Test
    @Order(6)
    void listExecutionsWithAMapRunArnFiltersByStatus() throws Exception {
        assertEquals(3, children(listExecutions(
                "{\"mapRunArn\": \"" + mapRunArn + "\", \"statusFilter\": \"SUCCEEDED\"}")).size());
        assertEquals(0, children(listExecutions(
                "{\"mapRunArn\": \"" + mapRunArn + "\", \"statusFilter\": \"FAILED\"}")).size());
    }

    @Test
    @Order(7)
    void listExecutionsWithAMapRunArnFiltersByRedrive() throws Exception {
        assertEquals(0, children(listExecutions(
                "{\"mapRunArn\": \"" + mapRunArn + "\", \"redriveFilter\": \"REDRIVEN\"}")).size());
        assertEquals(3, children(listExecutions(
                "{\"mapRunArn\": \"" + mapRunArn + "\", \"redriveFilter\": \"NOT_REDRIVEN\"}")).size());
    }

    @Test
    @Order(8)
    void listExecutionsWithAMapRunArnPagesThroughItsChildren() throws Exception {
        Response first = listExecutions("{\"mapRunArn\": \"" + mapRunArn + "\", \"maxResults\": 2}");
        String nextToken = first.jsonPath().getString("nextToken");
        assertNotNull(nextToken);
        assertEquals(2, children(first).size());

        Response second = listExecutions("{\"mapRunArn\": \"" + mapRunArn + "\", \"maxResults\": 2, "
                + "\"nextToken\": \"" + nextToken + "\"}");
        assertEquals(1, children(second).size());
        assertNull(second.jsonPath().getString("nextToken"));
    }

    @Test
    @Order(9)
    void listExecutionsWithAMapRunArnAndAStateMachineArnIsAValidationError() {
        Response response = listExecutions("{\"mapRunArn\": \"" + mapRunArn + "\", \"stateMachineArn\": \""
                + stateMachineArn + "\"}");

        response.then().statusCode(400);
        assertEquals("ValidationException", response.jsonPath().getString("__type"));
    }

    @Test
    @Order(10)
    void listExecutionsWithARedriveFilterAndNoMapRunArnIsAValidationError() {
        Response response = listExecutions("{\"stateMachineArn\": \"" + stateMachineArn
                + "\", \"redriveFilter\": \"REDRIVEN\"}");

        response.then().statusCode(400);
        assertEquals("ValidationException", response.jsonPath().getString("__type"));
    }

    @Test
    @Order(11)
    void listExecutionsOfAnUnknownMapRunIsResourceNotFound() {
        String unknown = mapRunArn.substring(0, mapRunArn.lastIndexOf(':') + 1)
                + "00000000-0000-0000-0000-000000000000";
        Response response = listExecutions("{\"mapRunArn\": \"" + unknown + "\"}");

        response.then().statusCode(400);
        assertEquals("ResourceNotFound", response.jsonPath().getString("__type"));
        assertEquals("Resource not found: '" + unknown + "'", response.jsonPath().getString("message"));
    }

    @Test
    @Order(12)
    void listExecutionsWithAnArnThatIsNoMapRunArnIsInvalidArn() {
        for (String arn : List.of("not-an-arn", stateMachineArn, parentExecutionArn)) {
            Response response = listExecutions("{\"mapRunArn\": \"" + arn + "\"}");

            response.then().statusCode(400);
            assertEquals("InvalidArn", response.jsonPath().getString("__type"), arn);
        }
    }

    @Test
    @Order(13)
    void listExecutionsOfTheStateMachineDoesNotListItsChildren() throws Exception {
        List<JsonNode> executions = children(listExecutions("{\"stateMachineArn\": \"" + stateMachineArn + "\"}"));

        assertEquals(1, executions.size());
        assertEquals(parentExecutionArn, executions.get(0).path("executionArn").asString());
        assertFalse(executions.get(0).has("mapRunArn"));
    }

    @Test
    @Order(14)
    void describeExecutionOfAChildThatDoesNotExistFails() {
        String missing = parentExecutionArn.replace(":execution:" + PARENT + ":",
                ":execution:" + PARENT + "/Fan:");
        Response response = given()
                .header("X-Amz-Target", "AWSStepFunctions.DescribeExecution")
                .contentType(SFN_CONTENT_TYPE)
                .body("{\"executionArn\": \"" + missing + "\"}")
                .when().post("/");

        response.then().statusCode(400);
        assertEquals("ExecutionDoesNotExist", response.jsonPath().getString("__type"));
    }

    @Test
    @Order(15)
    void aBatchedChildCountsTheItemsOfItsBatch() throws Exception {
        String batchedArn = createStateMachine(PARENT + "-batched", """
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "Fan",
                  "States": {
                    "Fan": {
                      "Type": "Map", "Label": "Fan", "End": true,
                      "Items": [1, 2, 3, 4, 5],
                      "ItemBatcher": {"MaxItemsPerBatch": 2},
                      "ItemProcessor": {
                        "ProcessorConfig": {"Mode": "DISTRIBUTED", "ExecutionType": "STANDARD"},
                        "StartAt": "Keep",
                        "States": {"Keep": {"Type": "Pass", "End": true}}
                      }
                    }
                  }
                }
                """);
        String execArn = startExecution(batchedArn, "{}");
        assertEquals("SUCCEEDED", waitForTerminalState(execArn).jsonPath().getString("status"));

        List<Integer> counts = new ArrayList<>();
        for (JsonNode child : children(listExecutions(
                "{\"mapRunArn\": \"" + mapRunArnFromHistory(execArn) + "\"}"))) {
            counts.add(child.path("itemCount").asInt());
        }
        counts.sort(null);

        assertEquals(List.of(1, 2, 2), counts);
    }

    @Test
    @Order(16)
    void aFailedChildIsListedAsFailedWithItsError() throws Exception {
        String failingArn = createStateMachine(PARENT + "-failing", mapDefinition("STANDARD",
                "\"ToleratedFailureCount\": 3,", "{\"Boom\": {\"Type\": \"Fail\", \"Error\": \"Boom\", "
                        + "\"Cause\": \"item failed\"}}", "Boom"));
        String execArn = startExecution(failingArn, "{}");
        assertEquals("SUCCEEDED", waitForTerminalState(execArn).jsonPath().getString("status"));
        String failingRun = mapRunArnFromHistory(execArn);

        List<JsonNode> failed = children(listExecutions(
                "{\"mapRunArn\": \"" + failingRun + "\", \"statusFilter\": \"FAILED\"}"));
        assertEquals(3, failed.size());

        Response response = describeExecution(failed.get(0).path("executionArn").asString());
        assertEquals("FAILED", response.jsonPath().getString("status"));
        assertEquals("Boom", response.jsonPath().getString("error"));
        assertEquals("item failed", response.jsonPath().getString("cause"));
        List<JsonNode> events = history(failed.get(0).path("executionArn").asString());
        assertEquals("ExecutionFailed", events.get(events.size() - 1).path("type").asString());
    }

    @Test
    @Order(17)
    void anExpressChildIsListedAndDescribedButHasNoHistoryAndCannotBeStopped() throws Exception {
        String expressArn = createStateMachine(PARENT + "-express", mapDefinition("EXPRESS", "",
                "{\"Keep\": {\"Type\": \"Pass\", \"End\": true}}", "Keep"));
        String execArn = startExecution(expressArn, "{}");
        assertEquals("SUCCEEDED", waitForTerminalState(execArn).jsonPath().getString("status"));
        String expressRun = mapRunArnFromHistory(execArn);

        List<JsonNode> listed = children(listExecutions("{\"mapRunArn\": \"" + expressRun + "\"}"));
        assertEquals(3, listed.size());
        for (JsonNode child : listed) {
            assertEquals(expressRun, child.path("mapRunArn").asString());
            assertEquals(1, child.path("itemCount").asInt());
            assertEquals("SUCCEEDED", child.path("status").asString());
            assertTrue(child.path("executionArn").asString().contains(":execution:" + PARENT + "-express/Fan:"),
                    "unexpected child ARN: " + child.path("executionArn"));
        }
        assertEquals(3, children(listExecutions(
                "{\"mapRunArn\": \"" + expressRun + "\", \"statusFilter\": \"SUCCEEDED\"}")).size());

        String childArn = listed.get(0).path("executionArn").asString();
        Response described = describeExecution(childArn);
        assertEquals("SUCCEEDED", described.jsonPath().getString("status"));
        assertEquals(expressRun, described.jsonPath().getString("mapRunArn"));
        assertEquals(listed.get(0).path("stateMachineArn").asString(),
                described.jsonPath().getString("stateMachineArn"));
        assertNotNull(described.jsonPath().getString("output"));

        assertExecutionDoesNotExist(sfn("GetExecutionHistory", "{\"executionArn\": \"" + childArn + "\"}"));
        assertExecutionDoesNotExist(sfn("StopExecution", "{\"executionArn\": \"" + childArn + "\"}"));
        assertEquals("SUCCEEDED", describeExecution(childArn).jsonPath().getString("status"));
    }

    @Test
    @Order(18)
    void stopExecutionAbortsARunningChildAndItsItemFails() throws Exception {
        String waitingArn = createStateMachine(PARENT + "-stopped", mapDefinition("STANDARD",
                "\"ToleratedFailureCount\": 3,", "{\"Hold\": {\"Type\": \"Wait\", \"Seconds\": 60, \"End\": true}}",
                "Hold", "[1]"));
        String execArn = startExecution(waitingArn, "{}");
        String waitingRun = await("the child to be running")
                .atMost(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(20))
                .until(() -> findMapRunArn(execArn), arn -> arn != null && !runningChildren(arn).isEmpty());

        String childArn = runningChildren(waitingRun).get(0).path("executionArn").asString();
        given()
                .header("X-Amz-Target", "AWSStepFunctions.StopExecution")
                .contentType(SFN_CONTENT_TYPE)
                .body("{\"executionArn\": \"" + childArn + "\", \"error\": \"Manual\", \"cause\": \"probe\"}")
                .when().post("/")
                .then().statusCode(200);

        Response child = describeExecution(childArn);
        assertEquals("ABORTED", child.jsonPath().getString("status"));
        assertEquals("Manual", child.jsonPath().getString("error"));
        assertEquals("probe", child.jsonPath().getString("cause"));
        List<JsonNode> events = history(childArn);
        assertEquals("ExecutionAborted", events.get(events.size() - 1).path("type").asString());

        Response parent = waitForTerminalState(execArn);
        assertEquals("SUCCEEDED", parent.jsonPath().getString("status"),
                "cause: " + parent.jsonPath().getString("cause"));
        assertEquals("ABORTED", describeExecution(childArn).jsonPath().getString("status"));
        Response run = given()
                .header("X-Amz-Target", "AWSStepFunctions.DescribeMapRun")
                .contentType(SFN_CONTENT_TYPE)
                .body("{\"mapRunArn\": \"" + waitingRun + "\"}")
                .when().post("/");
        assertEquals(1, run.jsonPath().getInt("itemCounts.failed"));
    }

    @Test
    @Order(19)
    void aChildStillRunningWhenItsMapFailsIsAborted() throws Exception {
        String failingArn = createStateMachine(PARENT + "-cut", """
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "Fan",
                  "States": {
                    "Fan": {
                      "Type": "Map", "Label": "Fan", "End": true,
                      "Items": [1, 2],
                      "ItemProcessor": {
                        "ProcessorConfig": {"Mode": "DISTRIBUTED", "ExecutionType": "STANDARD"},
                        "StartAt": "Pick",
                        "States": {
                          "Pick": {"Type": "Choice", "Default": "Hold",
                            "Choices": [{"Condition": "{% $states.input = 1 %}", "Next": "Pause"}]},
                          "Pause": {"Type": "Wait", "Seconds": 1, "Next": "Boom"},
                          "Boom": {"Type": "Fail", "Error": "Boom", "Cause": "item failed"},
                          "Hold": {"Type": "Wait", "Seconds": 60, "End": true}
                        }
                      }
                    }
                  }
                }
                """);
        String execArn = startExecution(failingArn, "{}");
        assertEquals("FAILED", waitForTerminalState(execArn).jsonPath().getString("status"));
        String cutRun = mapRunArnFromHistory(execArn);

        List<JsonNode> children = children(listExecutions("{\"mapRunArn\": \"" + cutRun + "\"}"));
        assertEquals(2, children.size());
        List<String> statuses = new ArrayList<>();
        for (JsonNode child : children) {
            statuses.add(child.path("status").asString());
        }
        statuses.sort(null);
        assertEquals(List.of("ABORTED", "FAILED"), statuses);
    }

    @Test
    @Order(20)
    void anotherAccountCannotDescribeReadOrListAChild() throws Exception {
        String childArn = children(listExecutions("{\"mapRunArn\": \"" + mapRunArn + "\"}"))
                .get(0).path("executionArn").asString();
        String body = "{\"executionArn\": \"" + childArn + "\"}";
        String list = "{\"mapRunArn\": \"" + mapRunArn + "\"}";

        assertExecutionDoesNotExist(sfnAs(OTHER_ACCOUNT, REGION, "DescribeExecution", body));
        assertExecutionDoesNotExist(sfnAs(OTHER_ACCOUNT, REGION, "GetExecutionHistory", body));
        assertExecutionDoesNotExist(sfnAs(OTHER_ACCOUNT, REGION, "StopExecution", body));
        assertResourceNotFound(sfnAs(OTHER_ACCOUNT, REGION, "ListExecutions", list));
        assertEquals("SUCCEEDED", describeExecution(childArn).jsonPath().getString("status"));
    }

    @Test
    @Order(21)
    void anotherRegionCannotDescribeReadOrListAChild() throws Exception {
        String childArn = children(listExecutions("{\"mapRunArn\": \"" + mapRunArn + "\"}"))
                .get(0).path("executionArn").asString();
        String body = "{\"executionArn\": \"" + childArn + "\"}";
        String list = "{\"mapRunArn\": \"" + mapRunArn + "\"}";

        Response described = sfnAs(ACCOUNT, OTHER_REGION, "DescribeExecution", body);
        described.then().statusCode(400);
        assertEquals("InvalidArn", described.jsonPath().getString("__type"));
        assertExecutionDoesNotExist(sfnAs(ACCOUNT, OTHER_REGION, "GetExecutionHistory", body));
        assertExecutionDoesNotExist(sfnAs(ACCOUNT, OTHER_REGION, "StopExecution", body));
        assertResourceNotFound(sfnAs(ACCOUNT, OTHER_REGION, "ListExecutions", list));
    }

    @Test
    @Order(22)
    void anotherAccountCannotStopARunningChild() throws Exception {
        String waitingArn = createStateMachine(PARENT + "-foreign-stop", mapDefinition("STANDARD",
                "\"ToleratedFailureCount\": 3,", "{\"Hold\": {\"Type\": \"Wait\", \"Seconds\": 60, \"End\": true}}",
                "Hold", "[1]"));
        String execArn = startExecution(waitingArn, "{}");
        String waitingRun = await("the child to be running")
                .atMost(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(20))
                .until(() -> findMapRunArn(execArn), arn -> arn != null && !runningChildren(arn).isEmpty());
        String childArn = runningChildren(waitingRun).get(0).path("executionArn").asString();
        String body = "{\"executionArn\": \"" + childArn + "\"}";

        assertExecutionDoesNotExist(sfnAs(OTHER_ACCOUNT, REGION, "StopExecution", body));
        assertEquals("RUNNING", describeExecution(childArn).jsonPath().getString("status"));

        sfn("StopExecution", body).then().statusCode(200);
        assertEquals("ABORTED", describeExecution(childArn).jsonPath().getString("status"));
        assertEquals("SUCCEEDED", waitForTerminalState(execArn).jsonPath().getString("status"));
    }

    @Test
    @Order(23)
    void theChildrenOfADeletedStateMachineAreNotFoundEvenOnceItIsMadeAgainUnderItsName() throws Exception {
        String definition = mapDefinition("STANDARD", "", "{\"Echo\": {\"Type\": \"Pass\", \"End\": true}}", "Echo");
        String arn = createStateMachine(PARENT + "-deleted", definition);
        String execArn = startExecution(arn, "{}");
        assertEquals("SUCCEEDED", waitForTerminalState(execArn).jsonPath().getString("status"));
        String run = mapRunArnFromHistory(execArn);
        String list = "{\"mapRunArn\": \"" + run + "\"}";
        String childArn = children(listExecutions(list)).get(0).path("executionArn").asString();
        String body = "{\"executionArn\": \"" + childArn + "\"}";
        assertEquals("SUCCEEDED", describeExecution(childArn).jsonPath().getString("status"));

        sfn("DeleteStateMachine", "{\"stateMachineArn\": \"" + arn + "\"}").then().statusCode(200);
        createStateMachine(PARENT + "-deleted", definition);

        assertExecutionDoesNotExist(sfn("DescribeExecution", body));
        assertExecutionDoesNotExist(sfn("GetExecutionHistory", body));
        assertExecutionDoesNotExist(sfn("StopExecution", body));
        assertEquals(0, children(listExecutions(list)).size());
    }

    // ──────────────────────────── Helpers ────────────────────────────

    private static Response sfn(String operation, String body) {
        return given()
                .header("X-Amz-Target", "AWSStepFunctions." + operation)
                .contentType(SFN_CONTENT_TYPE)
                .body(body)
                .when().post("/");
    }

    private static Response sfnAs(String account, String region, String operation, String body) {
        return given()
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account + "/20260101/" + region
                        + "/states/aws4_request, SignedHeaders=host, Signature=abc")
                .header("X-Amz-Target", "AWSStepFunctions." + operation)
                .contentType(SFN_CONTENT_TYPE)
                .body(body)
                .when().post("/");
    }

    private static void assertExecutionDoesNotExist(Response response) {
        response.then().statusCode(400);
        assertEquals("ExecutionDoesNotExist", response.jsonPath().getString("__type"));
    }

    private static void assertResourceNotFound(Response response) {
        response.then().statusCode(400);
        assertEquals("ResourceNotFound", response.jsonPath().getString("__type"));
    }

    private static List<JsonNode> runningChildren(String mapRun) {
        try {
            return children(listExecutions("{\"mapRunArn\": \"" + mapRun + "\", \"statusFilter\": \"RUNNING\"}"));
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String mapDefinition(String executionType, String tolerance, String states, String startAt) {
        return mapDefinition(executionType, tolerance, states, startAt, "[{\"n\": 1}, {\"n\": 2}, {\"n\": 3}]");
    }

    private static String mapDefinition(String executionType, String tolerance, String states, String startAt,
                                        String items) {
        return """
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "Fan",
                  "States": {
                    "Fan": {
                      "Type": "Map", "Label": "Fan", "End": true,
                      "Items": ITEMS,
                      TOLERANCE
                      "ItemProcessor": {
                        "ProcessorConfig": {"Mode": "DISTRIBUTED", "ExecutionType": "EXECUTION_TYPE"},
                        "StartAt": "START_AT",
                        "States": STATES
                      }
                    }
                  }
                }
                """.replace("ITEMS", items)
                .replace("TOLERANCE", tolerance)
                .replace("EXECUTION_TYPE", executionType)
                .replace("START_AT", startAt)
                .replace("STATES", states);
    }

    private static List<JsonNode> children(Response response) throws Exception {
        response.then().statusCode(200);
        List<JsonNode> executions = new ArrayList<>();
        for (JsonNode execution : mapper.readTree(response.asString()).path("executions")) {
            executions.add(execution);
        }
        return executions;
    }

    private static Response listExecutions(String body) {
        return given()
                .header("X-Amz-Target", "AWSStepFunctions.ListExecutions")
                .contentType(SFN_CONTENT_TYPE)
                .body(body)
                .when().post("/");
    }

    private static List<JsonNode> history(String executionArn) throws Exception {
        Response history = given()
                .header("X-Amz-Target", "AWSStepFunctions.GetExecutionHistory")
                .contentType(SFN_CONTENT_TYPE)
                .body("{\"executionArn\": \"" + executionArn + "\"}")
                .when().post("/");
        history.then().statusCode(200);
        List<JsonNode> events = new ArrayList<>();
        for (JsonNode event : mapper.readTree(history.asString()).path("events")) {
            events.add(event);
        }
        return events;
    }

    private static String mapRunArnFromHistory(String executionArn) {
        String found = findMapRunArn(executionArn);
        if (found == null) {
            return fail("no MapRunStarted event in the history of " + executionArn);
        }
        return found;
    }

    private static String findMapRunArn(String executionArn) {
        try {
            for (JsonNode event : history(executionArn)) {
                if ("MapRunStarted".equals(event.path("type").asString())) {
                    return event.path("mapRunStartedEventDetails").path("mapRunArn").asString();
                }
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    private static String createStateMachine(String name, String definition) {
        Response resp = given()
                .header("X-Amz-Target", "AWSStepFunctions.CreateStateMachine")
                .contentType(SFN_CONTENT_TYPE)
                .body("""
                        {"name": "%s", "roleArn": "%s", "definition": %s}
                        """.formatted(name, ROLE_ARN, quote(definition)))
                .when().post("/");
        resp.then().statusCode(200);
        return resp.jsonPath().getString("stateMachineArn");
    }
}
