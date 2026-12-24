package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.HistoryEvent;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What a state machine's log group receives of an execution's events, and what an execution never waits for. */
class ExecutionLogsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "111122223333";
    private static final String GROUP = "/aws/vendedlogs/states/orders";
    private static final String GROUP_ARN = "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:" + GROUP + ":*";
    private static final String MACHINE_ARN = "arn:aws:states:us-east-1:" + ACCOUNT + ":stateMachine:orders";
    private static final String EXECUTION_ARN = "arn:aws:states:us-east-1:" + ACCOUNT + ":execution:orders:run";
    private static final String ROLE_ARN = "arn:aws:iam::" + ACCOUNT + ":role/orders";
    private static final String KEY = "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/11111111-2222-3333-4444-555555555555";
    // 2024-04-24T11:54:30.672Z, the event of the published log line
    private static final long TIME = 1_713_959_670_672L;

    private final RecordingSink sink = new RecordingSink();
    private final ServiceCallAuthorizer authorizer = mock(ServiceCallAuthorizer.class);
    private final StepFunctionsKeyAuthorizer keyAuthorizer = mock(StepFunctionsKeyAuthorizer.class);
    private final ExecutionLogs logs =
            new ExecutionLogs(sink, authorizer, null, keyAuthorizer, MAPPER, false, 1_000);

    /** The line published in the README of aws-samples/masking-sensitive-express-step-functions, member for member. */
    @Test
    void aLineIsTheEventWithItsOwnMembersAsStrings() {
        record(execution("ALL", true, GROUP_ARN), event(1, "ExecutionStarted", TIME, Map.of(
                "input", "{\"name\":\"a\"}", "inputDetails", Map.of("truncated", false), "roleArn", "arn:aws:iam::1:role/r")));

        assertEquals(List.of(ACCOUNT + " us-east-1 " + GROUP + " states/orders/2024-04-24-11-50/00000000"), sink.puts);
        assertEquals(TIME, sink.events.getFirst().timestamp());
        assertEquals(MAPPER.readTree("""
                {"id":"1","type":"ExecutionStarted",
                 "details":{"input":"{\\"name\\":\\"a\\"}","inputDetails":{"truncated":false},
                            "roleArn":"arn:aws:iam::1:role/r"},
                 "previous_event_id":"0","event_timestamp":"1713959670672",
                 "execution_arn":"%s","redrive_count":"0"}""".formatted(EXECUTION_ARN)), line(0));
        assertTrue(sink.events.getFirst().message().startsWith("{\"id\":\"1\",\"type\":\"ExecutionStarted\",\"details\":{"));
    }

    @Test
    void anEventWithoutDetailsHasAnEmptyObject() {
        record(execution("ALL", true, GROUP_ARN), event(4, "LambdaFunctionStarted", TIME, null));

        assertEquals(MAPPER.createObjectNode(), line(0).path("details"));
        assertEquals("3", line(0).path("previous_event_id").asString());
    }

    /** Rows of the guide's table: the lowest level each type is logged at, and what the table does not list. */
    @ParameterizedTest
    @CsvSource({"ExecutionFailed,FATAL", "ExecutionAborted,FATAL", "ExecutionTimedOut,FATAL", "TaskFailed,ERROR",
            "FailStateEntered,ERROR", "LambdaFunctionTimedOut,ERROR", "MapIterationAborted,ERROR", "WaitStateAborted,ERROR",
            "MapRunFailed,ERROR", "TaskSubmitFailed,ERROR", "ExecutionStarted,ALL", "ExecutionSucceeded,ALL",
            "TaskStateEntered,ALL", "MapIterationStarted,ALL", "ActivityFailed,ALL", "EvaluationFailed,ALL",
            "MapRunStarted,ALL"})
    void aLevelTakesTheEventsTheTableGivesIt(String type, String lowest) {
        List<String> levels = List.of("OFF", "FATAL", "ERROR", "ALL");
        for (String level : levels) {
            sink.events.clear();
            record(execution(level, true, GROUP_ARN), event(2, type, TIME, null));
            assertEquals(levels.indexOf(level) >= levels.indexOf(lowest) ? 1 : 0, sink.events.size(), level);
        }
    }

    @Test
    void withoutExecutionDataALineKeepsTheEventAndLosesItsPayload() {
        Execution execution = execution("ALL", false, GROUP_ARN);
        record(execution, event(2, "TaskScheduled", TIME, Map.of("resource", "sendMessage", "parameters", "{\"a\":1}")),
                event(3, "TaskSucceeded", TIME, Map.of("resource", "sendMessage", "output", "{}",
                        "outputDetails", Map.of("truncated", false))),
                event(4, "TaskFailed", TIME, Map.of("error", "Some.Error", "cause", "{not json")));

        assertEquals(MAPPER.readTree("{\"resource\":\"sendMessage\"}"), line(0).path("details"));
        assertEquals(MAPPER.readTree("{\"resource\":\"sendMessage\"}"), line(1).path("details"));
        assertEquals(MAPPER.readTree("{\"error\":\"Some.Error\",\"cause\":\"{not json\"}"), line(2).path("details"));
    }

    /** The cause of a failed {@code .sync} task describes the child, and the child's own cause may describe another. */
    @Test
    void withoutExecutionDataTheCauseOfAFailedChildLosesTheChildsInput() {
        ObjectNode grandchild = child("inner secret").put("Cause", "plain");
        ObjectNode child = child("outer secret").put("Cause", grandchild.toString());
        HistoryEvent failed = event(5, "ExecutionFailed", TIME, Map.of("error", "States.TaskFailed", "cause", child.toString()));

        record(execution("ERROR", false, GROUP_ARN), failed);
        record(execution("ERROR", true, GROUP_ARN), failed);

        String redacted = line(0).path("details").path("cause").asString();
        JsonNode cause = MAPPER.readTree(redacted);
        assertEquals("FAILED", cause.path("Status").asString());
        assertEquals("plain", MAPPER.readTree(cause.path("Cause").asString()).path("Cause").asString());
        assertTrue(!redacted.contains("secret") && !redacted.contains("InputDetails"), redacted);
        assertEquals(child.toString(), line(1).path("details").path("cause").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"input", "output"})
    void dataOverTheLimitIsCutAndFlagged(String field) {
        String fits = "x".repeat(ExecutionLogs.MAX_DATA_BYTES);
        // Each é is two bytes and each quote two once escaped, so the limit falls inside the last one.
        String over = "x" + "é\"".repeat(ExecutionLogs.MAX_DATA_BYTES / 4);
        Map<String, Object> details = Map.of(field, over, field + "Details", Map.of("truncated", false));

        record(execution("ALL", true, GROUP_ARN),
                event(1, "ExecutionStarted", TIME, Map.of(field, fits, field + "Details", Map.of("truncated", false))),
                event(2, "PassStateEntered", TIME, details));

        assertEquals(fits, line(0).path("details").path(field).asString());
        assertEquals(false, line(0).path("details").path(field + "Details").path("truncated").asBoolean());
        assertEquals(over.substring(0, over.length() - 1), line(1).path("details").path(field).asString());
        assertEquals(true, line(1).path("details").path(field + "Details").path("truncated").asBoolean());
        assertEquals(over, details.get(field));
    }

    @Test
    void aStreamCoversTenMinutes() {
        assertEquals("states/orders/2022-11-10-15-50/00000000",
                ExecutionLogs.logStream("orders", Instant.parse("2022-11-10T15:52:19Z")));
        assertEquals("states/orders/2022-11-10-15-00/00000000",
                ExecutionLogs.logStream("orders", Instant.parse("2022-11-10T15:09:59.999Z")));

        record(execution("ALL", true, GROUP_ARN), event(1, "ExecutionStarted", TIME, null),
                event(2, "WaitStateEntered", TIME, null), event(3, "WaitStateExited", TIME + 600_000, null));

        String log = ACCOUNT + " us-east-1 " + GROUP + " states/orders/2024-04-24-";
        assertEquals(List.of(log + "11-50/00000000", log + "12-00/00000000"), sink.puts);
        assertEquals(3, sink.events.size());
    }

    /** PutLogEvents takes 1,048,576 bytes a batch. */
    @Test
    void aBatchStaysWithinWhatPutLogEventsTakes() {
        Map<String, Object> details = Map.of("input", "x".repeat(200_000));
        record(execution("ALL", true, GROUP_ARN), event(1, "PassStateEntered", TIME, details),
                event(2, "PassStateEntered", TIME, details), event(3, "PassStateEntered", TIME, details),
                event(4, "PassStateEntered", TIME, details), event(5, "PassStateEntered", TIME, details),
                event(6, "PassStateEntered", TIME, details));

        assertEquals(2, sink.puts.size());
        assertEquals(6, sink.events.size());
        assertTrue(sink.largestBatch <= 1_048_576, () -> sink.largestBatch + " bytes");
    }

    @ParameterizedTest
    @ValueSource(strings = {"orders", "arn:aws:s3:::orders", "arn:aws:logs:us-east-1:111122223333:destination:orders",
            "arn:aws:logs:us-east-1:444455556666:log-group:orders:*"})
    void aDestinationThatIsNoLogGroupOfTheAccountTakesNothing(String destination) {
        record(execution("ALL", true, destination), event(1, "ExecutionStarted", TIME, null));

        assertEquals(List.of(), sink.puts);
    }

    @Test
    void aStateMachineStoredWithAnArnWithoutItsWildcardGoesOnLogging() {
        record(execution("ALL", true, GROUP_ARN.substring(0, GROUP_ARN.length() - 2)),
                event(1, "ExecutionStarted", TIME, null));

        assertTrue(sink.puts.getFirst().contains(" " + GROUP + " "), sink.puts::toString);
    }

    @Test
    void anExecutionStoredWithoutItsConfigurationLogsNothing() {
        Execution execution = execution("ALL", true, GROUP_ARN);
        execution.setStartedConfiguration(null);

        record(execution, event(1, "ExecutionAborted", TIME, null));

        assertEquals(List.of(), sink.puts);
    }

    /**
     * "you must allow delivery.logs.amazonaws.com to do kms:Decrypt action from your AWS KMS key policy", and "the
     * state machine's execution role needs the following policy", which allows kms:GenerateDataKey.
     */
    @ParameterizedTest
    @CsvSource({"ALLOW,,1", "DENY,,0", "ALLOW,not authorized,0"})
    void anEncryptedExecutionsKeyHasToLetItsRoleEncryptAndTheLogServiceDecrypt(Decision decision, String refusal,
                                                                               int delivered) {
        when(keyAuthorizer.logEncryptionRefusal(ROLE_ARN, new EncryptionKey(KEY, MACHINE_ARN)))
                .thenReturn(Optional.ofNullable(refusal));
        Execution execution = execution("ALL", true, GROUP_ARN);
        execution.getStartedConfiguration().setEncryptionConfiguration(
                MAPPER.createObjectNode().put("type", "CUSTOMER_MANAGED_KMS_KEY").put("kmsKeyId", KEY));
        when(authorizer.authorize("delivery.logs", "kms:Decrypt", KEY, MACHINE_ARN, ACCOUNT)).thenReturn(decision);

        record(execution, event(1, "ExecutionStarted", TIME, null));

        assertEquals(delivered, sink.events.size());
    }

    /** Recording only hands the event over, whatever the log group does with it later. */
    @Test
    void aLogGroupThatIsGoneFailsNeitherTheExecutionNorTheDelivery() {
        sink.failure = new AwsException("ResourceNotFoundException", "The specified log group does not exist.", 400);
        Consumer<HistoryEvent> recorder = logs.of(execution("ALL", true, GROUP_ARN));

        assertDoesNotThrow(() -> recorder.accept(event(1, "ExecutionStarted", TIME, null)));
        assertDoesNotThrow(logs::deliver);

        sink.failure = null;
        logs.deliver();
        assertEquals(List.of(), sink.events);
    }

    @Test
    void anExecutionIsNotHeldUpByEventsThatWait() {
        ExecutionLogs bounded = new ExecutionLogs(sink, authorizer, null, null, MAPPER, false, 2);
        Consumer<HistoryEvent> recorder = bounded.of(execution("ALL", true, GROUP_ARN));
        for (int id = 1; id <= 5; id++) {
            recorder.accept(event(id, "PassStateEntered", TIME, null));
        }
        assertEquals(List.of(), sink.puts);

        bounded.deliver();

        assertEquals(List.of("1", "2"), List.of(line(0).path("id").asString(), line(1).path("id").asString()));
        assertEquals(2, sink.events.size());
    }

    @Test
    void aResetDropsTheEventsThatWait() {
        logs.of(execution("ALL", true, GROUP_ARN)).accept(event(1, "ExecutionStarted", TIME, null));

        logs.beforeReset();
        logs.clear();
        logs.afterReset();
        logs.deliver();

        assertEquals(List.of(), sink.puts);
    }

    // Catches: events of a closed account that are still delivered, and another account's that no longer are.
    @Test
    void aPurgeDropsTheEventsOfItsAccountThatWait() {
        logs.of(execution("ALL", true, GROUP_ARN)).accept(event(1, "ExecutionStarted", TIME, null));

        logs.purgeAccount("222222222222");
        logs.deliver();
        assertEquals(1, sink.puts.size());

        logs.of(execution("ALL", true, GROUP_ARN)).accept(event(2, "ExecutionSucceeded", TIME, null));
        logs.purgeAccount(AwsArnUtils.parse(MACHINE_ARN).accountId());
        logs.deliver();
        assertEquals(1, sink.puts.size());
    }

    private void record(Execution execution, HistoryEvent... events) {
        Consumer<HistoryEvent> recorder = logs.of(execution);
        List.of(events).forEach(recorder);
        logs.deliver();
    }

    private static ObjectNode child(String secret) {
        ObjectNode child = MAPPER.createObjectNode();
        child.put("ExecutionArn", EXECUTION_ARN).put("StateMachineArn", MACHINE_ARN).put("Status", "FAILED")
                .put("Input", "{\"secret\":\"" + secret + "\"}").putObject("InputDetails").put("Included", true);
        return child;
    }

    private static HistoryEvent event(long id, String type, long time, Map<String, Object> details) {
        HistoryEvent event = new HistoryEvent();
        event.setId(id);
        event.setPreviousEventId(id - 1);
        event.setType(type);
        event.setTimestamp(time / 1000.0);
        event.setDetails(details);
        return event;
    }

    private static Execution execution(String level, boolean includeExecutionData, String logGroupArn) {
        ObjectNode configuration = MAPPER.createObjectNode().put("level", level)
                .put("includeExecutionData", includeExecutionData);
        configuration.putArray("destinations").addObject().putObject("cloudWatchLogsLogGroup")
                .put("logGroupArn", logGroupArn);
        StateMachine stateMachine = new StateMachine();
        stateMachine.setName("orders");
        stateMachine.setRoleArn(ROLE_ARN);
        stateMachine.setLoggingConfiguration(configuration);
        Execution execution = new Execution();
        execution.setExecutionArn(EXECUTION_ARN);
        execution.setStateMachineArn(MACHINE_ARN);
        execution.setStartedConfiguration(stateMachine);
        return execution;
    }

    private JsonNode line(int index) {
        return MAPPER.readTree(sink.events.get(index).message());
    }

    private static final class RecordingSink implements ContainerLogSink {
        private final List<String> puts = new ArrayList<>();
        private final List<Event> events = new ArrayList<>();
        private AwsException failure;
        private int largestBatch;

        @Override
        public ContainerLogSink writingAs(Writer writer) {
            throw new AssertionError("Vended log delivery writes a state machine's log, not its role");
        }

        @Override
        public ContainerLogSink writingAsSession(String accountId, String accessKeyId) {
            throw new AssertionError("Vended log delivery writes a state machine's log, not a session of its role");
        }

        @Override
        public void ensureGroup(String accountId, String logGroup, String kmsKeyArn, String region) {
            throw new AssertionError("Step Functions creates no log group");
        }

        @Override
        public void ensureStream(String accountId, String logGroup, String logStream, String region) {
        }

        @Override
        public void putEvents(String accountId, String logGroup, String logStream, List<Event> batch, String region) {
            if (failure != null) {
                throw failure;
            }
            puts.add(accountId + " " + region + " " + logGroup + " " + logStream);
            events.addAll(batch);
            largestBatch = Math.max(largestBatch, batch.stream()
                    .mapToInt(event -> event.message().getBytes(StandardCharsets.UTF_8).length + 26).sum());
        }
    }
}
