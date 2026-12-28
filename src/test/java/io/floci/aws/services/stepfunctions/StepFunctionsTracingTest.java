package io.floci.aws.services.stepfunctions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.XRayTraceIds;
import io.floci.aws.services.lambda.LambdaExecutorService;
import io.floci.aws.services.lambda.LambdaFunctionStore;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.xray.XrayGroupService;
import io.floci.aws.services.xray.XraySegmentRecorder;
import io.floci.aws.services.xray.XrayService;
import io.floci.aws.services.xray.model.Trace;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import jakarta.ws.rs.core.HttpHeaders;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The state machines of the real Step Functions service, executor and JSON handler on a controlled timeline write
 * their segments into the real X-Ray store when {@code tracingConfiguration.enabled} is true, and the functions
 * their Lambda tasks invoke continue the trace.
 */
@Timeout(60)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class StepFunctionsTracingTest {

    private static final Duration WAIT = Duration.ofSeconds(3);
    private static final String ROOT = "1-5f3b8a0e-3c9d4d8e9b7a2c1d4e5f6a7b";
    private static final String CALLER_SEGMENT = "53995c3f42cd8ad8";
    private static final String CALLER_HEADER = "Root=" + ROOT + ";Parent=" + CALLER_SEGMENT + ";Sampled=1";
    private static final String FUNCTION_NAME = "orders-fn";
    private static final String FUNCTION_ARN =
            "arn:aws:lambda:%s:%s:function:%s".formatted(StepFunctionsTimeline.REGION, StepFunctionsTimeline.ACCOUNT,
                    FUNCTION_NAME);
    private static final String PASSING = """
            {"StartAt": "P", "States": {"P": {"Type": "Pass", "End": true}}}
            """;
    private static final String FAILING = """
            {"StartAt": "F", "States": {"F": {"Type": "Fail", "Error": "Boom", "Cause": "probe"}}}
            """;
    private static final String WAITING = """
            {"StartAt": "W", "States": {"W": {"Type": "Wait", "Seconds": %d, "End": true}}}
            """.formatted(WAIT.toSeconds());
    private static final String CALLING_A_FUNCTION = """
            {"StartAt": "Call", "States": {"Call": {"Type": "Task", "Resource": "%s", "End": true}}}
            """.formatted(FUNCTION_ARN);
    private static final String CALLING_A_FUNCTION_THROUGH_THE_SDK = """
            {"StartAt": "Call", "States": {"Call": {"Type": "Task", "Resource": "arn:aws:states:::aws-sdk:lambda:invoke",
            "Parameters": {"FunctionName": "%s", "Payload": {}}, "End": true}}}
            """.formatted(FUNCTION_ARN);

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private XrayService xray;
    private LambdaExecutorService lambdaExecutor;
    private LambdaFunction function;
    private StepFunctionsTimeline sfn;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().xray().enabled()).thenReturn(true);
        InMemoryStorageFactory storage = new InMemoryStorageFactory(StepFunctionsTimeline.ACCOUNT);
        xray = new XrayService(storage, new XrayGroupService(storage));
        lambdaExecutor = mock(LambdaExecutorService.class);
        function = new LambdaFunction();
        function.setFunctionName(FUNCTION_NAME);
        function.setFunctionArn(FUNCTION_ARN);
        LambdaFunctionStore functionStore = mock(LambdaFunctionStore.class);
        when(functionStore.get(StepFunctionsTimeline.REGION, FUNCTION_NAME)).thenReturn(Optional.of(function));
        InvokeResult answered = new InvokeResult(200, null, "{\"ok\":true}".getBytes(StandardCharsets.UTF_8), null,
                "request-id");
        when(lambdaExecutor.invoke(eq(function), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(answered);
        when(lambdaExecutor.invokeInTrace(eq(function), any(byte[].class), isNull(), anyString()))
                .thenReturn(answered);
        sfn = new StepFunctionsTimeline(new StepFunctionsTraces(new XraySegmentRecorder(xray, config)),
                lambdaExecutor, functionStore);
    }

    @AfterEach
    void stopWorkers() {
        sfn.close();
    }

    private List<JsonNode> segmentsOf(String traceId) {
        List<JsonNode> segments = new ArrayList<>();
        for (Trace trace : xray.batchGetTraces(List.of(traceId), StepFunctionsTimeline.REGION).traces()) {
            for (String document : trace.getDocuments()) {
                segments.add(objectMapper.readTree(document));
            }
        }
        return segments;
    }

    @Test
    void aTracedExecutionWritesItsSegmentIntoTheTraceItWasStartedIn() {
        String machine = sfn.createStateMachine("orders", PASSING, false, true);

        JsonNode described = sfn.awaitEnded(sfn.startExecution(machine, "{}", CALLER_HEADER));

        XRayTraceIds.Header header = XRayTraceIds.parse(described.path("traceHeader").asString());
        assertEquals(ROOT, header.root());
        List<JsonNode> segments = segmentsOf(ROOT);
        assertEquals(1, segments.size());
        JsonNode segment = segments.get(0);
        assertEquals(header.parent(), segment.path("id").asString());
        assertEquals(CALLER_SEGMENT, segment.path("parent_id").asString());
        assertEquals("orders", segment.path("name").asString());
        assertEquals(XraySegmentRecorder.STATE_MACHINE_ORIGIN, segment.path("origin").asString());
        assertEquals(machine, segment.path("resource_arn").asString());
        assertFalse(segment.has("fault"));
    }

    @Test
    void startExecutionAnswersWithTheExecutionAndItsStartDateOnly() {
        String machine = sfn.createStateMachine("orders", PASSING, false, true);

        JsonNode started = sfn.call("StartExecution", sfn.request().put("stateMachineArn", machine)
                .put("input", "{}").put("traceHeader", CALLER_HEADER));
        sfn.awaitEnded(started.path("executionArn").asString());

        assertEquals(2, started.size());
        assertFalse(started.has("traceHeader"));
    }

    @Test
    void anExecutionStartedWithoutAHeaderBeginsATraceOfItsOwn() {
        String machine = sfn.createStateMachine("orders", PASSING, false, true);

        JsonNode described = sfn.awaitEnded(sfn.startExecution(machine, "{}"));

        String root = XRayTraceIds.parse(described.path("traceHeader").asString()).root();
        assertEquals(1, segmentsOf(root).size());
    }

    @Test
    void aFailedExecutionIsMarkedAsAFault() {
        String machine = sfn.createStateMachine("fails", FAILING, false, true);

        sfn.awaitEnded(sfn.startExecution(machine, "{}", CALLER_HEADER));

        JsonNode segment = segmentsOf(ROOT).get(0);
        assertTrue(segment.path("fault").asBoolean());
        assertFalse(segment.has("error"));
    }

    @Test
    void anExecutionStoppedWhileItsWorkerRunsIsRecordedOnceAsAnError() {
        String machine = sfn.createStateMachine("stopped", WAITING, false, true);
        String execution = sfn.startExecution(machine, "{}", CALLER_HEADER);
        sfn.time().awaitSleepers(1);

        sfn.stopExecution(execution, "Manual", "probe");
        sfn.time().advance(WAIT);
        sfn.awaitEnded(execution);

        List<JsonNode> segments = segmentsOf(ROOT);
        assertEquals(1, segments.size());
        assertTrue(segments.get(0).path("error").asBoolean());
        assertFalse(segments.get(0).has("fault"));
    }

    @Test
    void aStateMachineWithoutTracingWritesNoSegment() {
        String machine = sfn.createStateMachine("quiet", PASSING, false, false);

        JsonNode described = sfn.awaitEnded(sfn.startExecution(machine, "{}", CALLER_HEADER));

        assertTrue(segmentsOf(ROOT).isEmpty());
        assertEquals(CALLER_HEADER, described.path("traceHeader").asString());
    }

    @Test
    void anUnsampledRequestWritesNoSegment() {
        String machine = sfn.createStateMachine("orders", PASSING, false, true);
        String unsampled = "Root=" + ROOT + ";Parent=" + CALLER_SEGMENT + ";Sampled=0";

        sfn.awaitEnded(sfn.startExecution(machine, "{}", unsampled));

        assertTrue(segmentsOf(ROOT).isEmpty());
    }

    @Test
    void aSynchronousExpressExecutionIsTracedAndAnswersWithItsHeader() {
        String machine = sfn.createStateMachine("express", PASSING, true, true);

        JsonNode execution = sfn.startSyncExecution(machine, "{}", CALLER_HEADER);

        XRayTraceIds.Header header = XRayTraceIds.parse(execution.path("traceHeader").asString());
        assertEquals(ROOT, header.root());
        List<JsonNode> segments = segmentsOf(ROOT);
        assertEquals(1, segments.size());
        assertEquals(header.parent(), segments.get(0).path("id").asString());
        assertEquals("express", segments.get(0).path("name").asString());
    }

    private ObjectNode startRequestCarryingTheHttpHeader(String machine, String action, String httpHeader) {
        HttpHeaders headers = mock(HttpHeaders.class);
        when(headers.getHeaderString("X-Amzn-Trace-Id")).thenReturn(httpHeader);
        ObjectNode request = sfn.request().put("stateMachineArn", machine).put("input", "{}");
        return (ObjectNode) StepFunctionsJsonHandler.withTraceHeader(action, request, headers);
    }

    @Test
    void theHeaderOfTheHttpCallStartsAnExecutionInThatTrace() {
        String machine = sfn.createStateMachine("orders", PASSING, false, true);

        JsonNode started = sfn.call("StartExecution",
                startRequestCarryingTheHttpHeader(machine, "StartExecution", CALLER_HEADER));
        JsonNode described = sfn.awaitEnded(started.path("executionArn").asString());

        assertEquals(ROOT, XRayTraceIds.parse(described.path("traceHeader").asString()).root());
        List<JsonNode> segments = segmentsOf(ROOT);
        assertEquals(1, segments.size());
        assertEquals(CALLER_SEGMENT, segments.get(0).path("parent_id").asString());
    }

    @Test
    void theHeaderOfTheHttpCallStartsASynchronousExecutionInThatTrace() {
        String machine = sfn.createStateMachine("express", PASSING, true, true);

        JsonNode execution = sfn.call("StartSyncExecution",
                startRequestCarryingTheHttpHeader(machine, "StartSyncExecution", CALLER_HEADER));

        assertEquals(ROOT, XRayTraceIds.parse(execution.path("traceHeader").asString()).root());
        assertEquals(CALLER_SEGMENT, segmentsOf(ROOT).get(0).path("parent_id").asString());
    }

    @Test
    void theTraceHeaderOfTheBodyWinsOverTheHttpHeader() {
        String machine = sfn.createStateMachine("orders", PASSING, false, true);
        String otherRoot = "1-5f3b8a0e-aaaaaaaaaaaaaaaaaaaaaaaa";
        String bodyHeader = "Root=" + otherRoot + ";Parent=1111111111111111;Sampled=1";
        HttpHeaders headers = mock(HttpHeaders.class);
        when(headers.getHeaderString("X-Amzn-Trace-Id")).thenReturn(CALLER_HEADER);
        ObjectNode request = sfn.request().put("stateMachineArn", machine).put("input", "{}")
                .put("traceHeader", bodyHeader);

        JsonNode started = sfn.call("StartExecution",
                (ObjectNode) StepFunctionsJsonHandler.withTraceHeader("StartExecution", request, headers));
        sfn.awaitEnded(started.path("executionArn").asString());

        assertEquals(1, segmentsOf(otherRoot).size());
        assertTrue(segmentsOf(ROOT).isEmpty());
    }

    @Test
    void aLambdaTaskOfATracedExecutionContinuesItsTrace() {
        String machine = sfn.createStateMachine("calls", CALLING_A_FUNCTION, false, true);

        JsonNode described = sfn.awaitEnded(sfn.startExecution(machine, "{}", CALLER_HEADER));

        ArgumentCaptor<String> invoked = ArgumentCaptor.forClass(String.class);
        verify(lambdaExecutor).invokeInTrace(eq(function), any(byte[].class), isNull(), invoked.capture());
        verify(lambdaExecutor, never()).invoke(eq(function), any(byte[].class), eq(InvocationType.RequestResponse));
        assertEquals(described.path("traceHeader").asString(), invoked.getValue());
        assertEquals(ROOT, XRayTraceIds.parse(invoked.getValue()).root());
        assertEquals(XRayTraceIds.parse(invoked.getValue()).parent(), segmentsOf(ROOT).get(0).path("id").asString());
    }

    @Test
    void anSdkLambdaInvokeTaskOfATracedExecutionContinuesItsTrace() {
        String machine = sfn.createStateMachine("calls", CALLING_A_FUNCTION_THROUGH_THE_SDK, false, true);

        JsonNode described = sfn.awaitEnded(sfn.startExecution(machine, "{}", CALLER_HEADER));

        ArgumentCaptor<String> invoked = ArgumentCaptor.forClass(String.class);
        verify(lambdaExecutor).invokeInTrace(eq(function), any(byte[].class), isNull(), invoked.capture());
        verify(lambdaExecutor, never()).invoke(eq(function), any(byte[].class), eq(InvocationType.RequestResponse));
        assertEquals(described.path("traceHeader").asString(), invoked.getValue());
        assertEquals(XRayTraceIds.parse(invoked.getValue()).parent(), segmentsOf(ROOT).get(0).path("id").asString());
    }

    @Test
    void anSdkLambdaInvokeTaskOfAnUntracedExecutionInvokesAsBefore() {
        String machine = sfn.createStateMachine("calls", CALLING_A_FUNCTION_THROUGH_THE_SDK, false, false);

        sfn.awaitEnded(sfn.startExecution(machine, "{}", CALLER_HEADER));

        verify(lambdaExecutor).invoke(eq(function), any(byte[].class), eq(InvocationType.RequestResponse));
        verify(lambdaExecutor, never()).invokeInTrace(any(), any(byte[].class), any(), anyString());
    }

    @Test
    void aLambdaTaskOfAnUntracedExecutionInvokesAsBefore() {
        String machine = sfn.createStateMachine("calls", CALLING_A_FUNCTION, false, false);

        sfn.awaitEnded(sfn.startExecution(machine, "{}", CALLER_HEADER));

        verify(lambdaExecutor).invoke(eq(function), any(byte[].class), eq(InvocationType.RequestResponse));
        verify(lambdaExecutor, never()).invokeInTrace(any(), any(byte[].class), any(), anyString());
    }
}
