package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StepFunctionsTestClient;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The CloudWatch Logs log group of a state machine's logging configuration receives its executions' events. */
@QuarkusTest
class StepFunctionsExecutionLogsIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "527318460932";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/states";
    private static final String INPUT = "{\"marker\":\"payload\"}";
    private static final String PASS = """
            {"StartAt":"Keep","States":{"Keep":{"Type":"Pass","Next":"Done"},"Done":{"Type":"Succeed"}}}""";
    private static final String FAIL = """
            {"StartAt":"Keep","States":{"Keep":{"Type":"Pass","Next":"Stop"},
             "Stop":{"Type":"Fail","Error":"Orders.Rejected","Cause":"no stock"}}}""";
    private static final int SECONDS = 20;

    @TestHTTPResource
    URI endpoint;

    @Inject
    ExecutionLogs executionLogs;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private StepFunctionsTestClient states;
    private String group;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createLogGroup() {
        states = new StepFunctionsTestClient(endpoint.getPort(), cleanup);
        group = "/aws/vendedlogs/states/" + UUID.randomUUID();
        logs("CreateLogGroup", Map.of("logGroupName", group)).then().statusCode(200);
        cleanup.register(() -> logs("DeleteLogGroup", Map.of("logGroupName", group)));
    }

    /** At level ALL the log is the history, event for event. */
    @Test
    void aStandardExecutionLogsItsHistory() {
        String machine = machine("STANDARD", FAIL, "ALL", true);
        String execution = states.start(ACCOUNT, machine, INPUT);
        states.terminal(ACCOUNT, execution, SECONDS);

        List<JsonNode> lines = lines("ExecutionFailed");

        JsonNode history = MAPPER.readTree(states.request(ACCOUNT, "GetExecutionHistory",
                Map.of("executionArn", execution)).asString()).path("events");
        assertEquals(history.size(), lines.size());
        for (int i = 0; i < lines.size(); i++) {
            JsonNode event = history.get(i);
            ObjectNode expected = MAPPER.createObjectNode();
            expected.put("id", event.path("id").asString());
            expected.put("type", event.path("type").asString());
            expected.set("details", event.path(
                    StepFunctionsJsonHandler.historyEventDetailsField(event.path("type").asString())));
            expected.put("previous_event_id", event.path("previousEventId").asString());
            expected.put("event_timestamp", Long.toString(Math.round(event.path("timestamp").asDouble() * 1000)));
            expected.put("execution_arn", execution);
            expected.put("redrive_count", "0");
            assertEquals(expected, lines.get(i));
        }
        String stream = logs("DescribeLogStreams", Map.of("logGroupName", group))
                .jsonPath().getString("logStreams[0].logStreamName");
        assertTrue(stream.startsWith("states/" + machine.substring(machine.lastIndexOf(':') + 1) + "/"), stream);
    }

    /** An Express execution's log is the only record AWS keeps of it, however it is started. */
    @ParameterizedTest
    @CsvSource({"StartExecution", "StartSyncExecution"})
    void anExpressExecutionLogsItsEvents(String operation) {
        Response started = states.request(ACCOUNT, operation, Map.of("input", INPUT,
                "stateMachineArn", machine("EXPRESS", PASS, "ALL", true)));
        started.then().statusCode(200);

        List<JsonNode> lines = lines("ExecutionSucceeded");

        assertEquals(List.of("ExecutionStarted", "PassStateEntered", "PassStateExited", "SucceedStateEntered",
                "SucceedStateExited", "ExecutionSucceeded"), types(lines));
        lines.forEach(line -> assertEquals(started.jsonPath().getString("executionArn"),
                line.path("execution_arn").asString()));
        assertEquals(INPUT, lines.getFirst().path("details").path("input").asString());
    }

    @ParameterizedTest
    @CsvSource({"ERROR,FailStateEntered ExecutionFailed", "FATAL,ExecutionFailed"})
    void aLevelBelowAllLogsOnlyItsEvents(String level, String types) {
        states.request(ACCOUNT, "StartSyncExecution", Map.of("input", INPUT,
                "stateMachineArn", machine("EXPRESS", FAIL, level, false))).then().statusCode(200);

        List<JsonNode> lines = lines("ExecutionFailed");

        assertEquals(List.of(types.split(" ")), types(lines));
        assertFalse(lines.toString().contains("payload"), lines::toString);
        assertEquals("Orders.Rejected", lines.getLast().path("details").path("error").asString());
        assertEquals("no stock", lines.getLast().path("details").path("cause").asString());
    }

    @Test
    void anExecutionWithNothingToLogMakesNoStream() {
        states.request(ACCOUNT, "StartSyncExecution", Map.of("input", INPUT,
                "stateMachineArn", machine("EXPRESS", PASS, "ERROR", true))).then().statusCode(200);
        executionLogs.deliver();

        assertEquals(List.of(), logs("DescribeLogStreams", Map.of("logGroupName", group))
                .jsonPath().getList("logStreams"));
    }

    @Test
    void anExecutionStoppedFromOutsideLogsThat() {
        String execution = states.start(ACCOUNT, machine("STANDARD", """
                {"StartAt":"Hold","States":{"Hold":{"Type":"Wait","Seconds":25,"End":true}}}""", "FATAL", true), INPUT);

        states.request(ACCOUNT, "StopExecution", Map.of("executionArn", execution, "error", "Operator",
                "cause", "stopped")).then().statusCode(200);

        assertEquals(MAPPER.readTree("{\"error\":\"Operator\",\"cause\":\"stopped\"}"),
                lines("ExecutionAborted").getFirst().path("details"));
    }

    /** The start of an execution made through a version names it, in the log as in the history. */
    @Test
    void anExecutionOfAVersionNamesIt() {
        String version = states.request(ACCOUNT, "PublishStateMachineVersion",
                Map.of("stateMachineArn", machine("EXPRESS", PASS, "ALL", true)))
                .jsonPath().getString("stateMachineVersionArn");
        states.request(ACCOUNT, "StartSyncExecution", Map.of("stateMachineArn", version)).then().statusCode(200);

        assertEquals(version, lines("ExecutionSucceeded").getFirst().path("details")
                .path("stateMachineVersionArn").asString());
    }

    /**
     * "You can examine the redrive details of Express workflow executions in a Map Run on the Step Functions console if
     * you've enabled logging on the parent workflow." Each child is an execution of its own, with its own event ids,
     * under the ARN a ResultWriter gives it.
     */
    @Test
    void anExpressChildOfADistributedMapLogsItsEvents() {
        String machine = machine("STANDARD", distributedMap("EXPRESS"), "ALL", true);
        String execution = states.start(ACCOUNT, machine, "[{\"stock\":1},{\"stock\":0}]");
        Response ended = states.terminal(ACCOUNT, execution, SECONDS);
        assertEquals("SUCCEEDED", ended.jsonPath().getString("status"), ended.asString());

        Map<String, List<JsonNode>> byExecution = lines("ExecutionSucceeded", "ExecutionFailed").stream()
                .collect(Collectors.groupingBy(line -> line.path("execution_arn").asString()));

        String kept = MAPPER.readTree(ended.jsonPath().getString("output")).path(0).path("ExecutionArn").asString();
        assertTrue(kept.startsWith(machine.replace(":stateMachine:", ":execution:") + "/Items:"), kept);
        List<JsonNode> succeeded = byExecution.remove(kept);
        assertEquals(List.of("ExecutionStarted", "ChoiceStateEntered", "ChoiceStateExited", "PassStateEntered",
                "PassStateExited", "ExecutionSucceeded"), types(succeeded));
        assertEquals(List.of("1", "2", "3", "4", "5", "6"),
                succeeded.stream().map(line -> line.path("id").asString()).toList());
        assertEquals("{\"stock\":1}", succeeded.getFirst().path("details").path("input").asString());
        assertEquals("{\"stock\":1}", succeeded.getLast().path("details").path("output").asString());

        List<String> parent = types(byExecution.remove(execution));
        assertTrue(parent.contains("MapRunSucceeded") && !parent.contains("PassStateEntered"), parent::toString);

        assertEquals(1, byExecution.size(), byExecution::toString);
        List<JsonNode> failed = byExecution.values().iterator().next();
        assertEquals(List.of("ExecutionStarted", "ChoiceStateEntered", "ChoiceStateExited", "FailStateEntered",
                "ExecutionFailed"), types(failed));
        assertEquals("Orders.Rejected", failed.getLast().path("details").path("error").asString());
    }

    /** A child still running when its parent's time is up is cut, which is no failure of its own to log. */
    @Test
    void anExpressChildCutByItsParentsTimeoutLogsNoEnd() {
        String execution = states.start(ACCOUNT, machine("STANDARD", """
                {"StartAt":"Items","TimeoutSeconds":1,"States":{"Items":{"Type":"Map","End":true,
                 "ItemProcessor":{"ProcessorConfig":{"Mode":"DISTRIBUTED","ExecutionType":"EXPRESS"},
                  "StartAt":"Hold","States":{"Hold":{"Type":"Wait","Seconds":25,"End":true}}}}}}""", "ALL", true), "[1]");
        assertEquals("TIMED_OUT", states.terminal(ACCOUNT, execution, SECONDS).jsonPath().getString("status"));

        List<JsonNode> child = lines("ExecutionTimedOut").stream()
                .filter(line -> !execution.equals(line.path("execution_arn").asString())).toList();

        assertEquals(List.of("ExecutionStarted", "WaitStateEntered"), types(child));
    }

    /** No AWS page says that a Standard child logs. Its parent's log ends once the Map Run has. */
    @Test
    void aStandardChildOfADistributedMapLogsNothing() {
        String execution = states.start(ACCOUNT, machine("STANDARD", distributedMap("STANDARD"), "ALL", true),
                "[{\"stock\":1},{\"stock\":0}]");
        states.terminal(ACCOUNT, execution, SECONDS);

        lines("ExecutionSucceeded").forEach(line -> assertEquals(execution, line.path("execution_arn").asString()));
    }

    private static String distributedMap(String executionType) {
        return """
                {"StartAt":"Items","States":{"Items":{"Type":"Map","Label":"Items","ToleratedFailureCount":1,
                 "ResultWriter":{"WriterConfig":{"Transformation":"NONE","OutputType":"JSON"}},"End":true,
                 "ItemProcessor":{"ProcessorConfig":{"Mode":"DISTRIBUTED","ExecutionType":"%s"},
                  "StartAt":"Check","States":{
                  "Check":{"Type":"Choice","Default":"Stop",
                   "Choices":[{"Variable":"$.stock","NumericGreaterThan":0,"Next":"Keep"}]},
                  "Keep":{"Type":"Pass","End":true},
                  "Stop":{"Type":"Fail","Error":"Orders.Rejected","Cause":"no stock"}}}}}}""".formatted(executionType);
    }

    /** CloudWatchLogsLogGroup in the API reference: "The ARN must end with :*". */
    @Test
    void aLogGroupArnWithoutItsWildcardIsRefusedAndChangesNothing() {
        String unqualified = "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:" + group;
        String name = "logged-" + UUID.randomUUID();

        assertUnqualified(states.request(ACCOUNT, "CreateStateMachine", Map.of("name", name, "definition", PASS,
                "roleArn", ROLE, "loggingConfiguration", logging("ALL", true, unqualified))));
        assertEquals(400, states.request(ACCOUNT, "DescribeStateMachine", Map.of("stateMachineArn",
                "arn:aws:states:us-east-1:" + ACCOUNT + ":stateMachine:" + name)).statusCode());

        String machine = machine("EXPRESS", PASS, "ERROR", true);
        assertUnqualified(states.request(ACCOUNT, "UpdateStateMachine", Map.of("stateMachineArn", machine,
                "definition", FAIL, "loggingConfiguration", logging("ALL", true, unqualified))));
        Response unchanged = states.request(ACCOUNT, "DescribeStateMachine", Map.of("stateMachineArn", machine));
        assertEquals(PASS, unchanged.jsonPath().getString("definition"));
        assertEquals("ERROR", unchanged.jsonPath().getString("loggingConfiguration.level"));
        assertEquals(unqualified + ":*", unchanged.jsonPath().getString(
                "loggingConfiguration.destinations[0].cloudWatchLogsLogGroup.logGroupArn"));
    }

    private static void assertUnqualified(Response response) {
        assertEquals(400, response.statusCode(), response.asString());
        assertTrue(response.jsonPath().getString("__type").endsWith("InvalidLoggingConfiguration"),
                response.asString());
        assertEquals("Invalid Logging Configuration: Log Group ARN must be provided with '*' qualifier.",
                response.jsonPath().getString("message"));
    }

    @Test
    void anExecutionRunsWhereItsLogGroupIsGone() {
        String machine = machine("EXPRESS", PASS, "ALL", true);
        logs("DeleteLogGroup", Map.of("logGroupName", group)).then().statusCode(200);

        assertEquals("SUCCEEDED", states.request(ACCOUNT, "StartSyncExecution", Map.of("stateMachineArn", machine))
                .jsonPath().getString("status"));
        executionLogs.deliver();

        assertEquals(List.of(), logs("DescribeLogGroups", Map.of("logGroupNamePrefix", group))
                .jsonPath().getList("logGroups"));
    }

    private String machine(String type, String definition, String level, boolean includeExecutionData) {
        String machine = states.createMachine(ACCOUNT, "logged-", definition, type, ROLE);
        states.request(ACCOUNT, "UpdateStateMachine", Map.of("stateMachineArn", machine, "definition", definition,
                "loggingConfiguration", logging(level, includeExecutionData,
                        "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:" + group + ":*"))).then().statusCode(200);
        return machine;
    }

    private static Map<String, Object> logging(String level, boolean includeExecutionData, String logGroupArn) {
        return Map.of("level", level, "includeExecutionData", includeExecutionData, "destinations",
                List.of(Map.of("cloudWatchLogsLogGroup", Map.of("logGroupArn", logGroupArn))));
    }

    /** The lines of the log group once one of each type of {@code last} is among them. */
    private List<JsonNode> lines(String... last) {
        return Awaitility.await("log lines of type " + List.of(last)).atMost(Duration.ofSeconds(SECONDS))
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(25))
                .until(() -> {
                    executionLogs.deliver();
                    return lines();
                }, lines -> types(lines).containsAll(List.of(last)));
    }

    private List<JsonNode> lines() {
        List<JsonNode> lines = new ArrayList<>();
        logs("FilterLogEvents", Map.of("logGroupName", group)).jsonPath().<String>getList("events.message")
                .forEach(message -> lines.add(MAPPER.readTree(message)));
        return lines;
    }

    private static List<String> types(List<JsonNode> lines) {
        return lines.stream().map(line -> line.path("type").asString()).toList();
    }

    private Response logs(String operation, Map<String, ?> request) {
        return states.json(ACCOUNT, "logs", "Logs_20140328." + operation, "application/x-amz-json-1.1", request);
    }
}
