package io.floci.aws.services.stepfunctions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.XRayTraceIds;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import io.floci.aws.services.xray.XrayGroupService;
import io.floci.aws.services.xray.XraySegmentRecorder;
import io.floci.aws.services.xray.XrayService;
import io.floci.aws.services.xray.model.Trace;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class StepFunctionsTracesTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String MACHINE_ARN = "arn:aws:states:us-east-1:000000000000:stateMachine:orders";
    private static final String EXECUTION_ARN = "arn:aws:states:us-east-1:000000000000:execution:orders:run-1";
    private static final String ROOT = "1-5f3b8a0e-3c9d4d8e9b7a2c1d4e5f6a7b";
    private static final String CALLER_SEGMENT = "53995c3f42cd8ad8";
    private static final String CALLER_HEADER = "Root=" + ROOT + ";Parent=" + CALLER_SEGMENT + ";Sampled=1";

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private XrayService xray;
    private XraySegmentRecorder recorder;
    private StepFunctionsTraces traces;

    @BeforeEach
    void setUp() {
        InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
        xray = new XrayService(storage, new XrayGroupService(storage));
        recorder = new XraySegmentRecorder(xray, config(true));
        traces = new StepFunctionsTraces(recorder);
    }

    private static EmulatorConfig config(boolean xrayEnabled) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().xray().enabled()).thenReturn(xrayEnabled);
        return config;
    }

    private StateMachine stateMachine(Boolean tracing) {
        StateMachine stateMachine = new StateMachine();
        stateMachine.setName("orders");
        stateMachine.setStateMachineArn(MACHINE_ARN);
        if (tracing != null) {
            stateMachine.setTracingConfiguration(objectMapper.createObjectNode().put("enabled", tracing));
        }
        return stateMachine;
    }

    private static Execution execution(String status) {
        Execution execution = new Execution();
        execution.setExecutionArn(EXECUTION_ARN);
        execution.setStateMachineArn(MACHINE_ARN);
        execution.setName("run-1");
        execution.setStatus(status);
        return execution;
    }

    private List<JsonNode> segmentsOf(String traceId) {
        List<JsonNode> segments = new ArrayList<>();
        for (Trace trace : xray.batchGetTraces(List.of(traceId), REGION).traces()) {
            for (String document : trace.getDocuments()) {
                segments.add(objectMapper.readTree(document));
            }
        }
        return segments;
    }

    @Test
    void aTracedExecutionContinuesTheTraceItWasStartedIn() {
        Execution execution = execution("RUNNING");

        traces.begin(execution, stateMachine(true), CALLER_HEADER);
        String header = traces.header(EXECUTION_ARN);
        execution.setStatus("SUCCEEDED");
        traces.end(execution);

        XRayTraceIds.Header parsed = XRayTraceIds.parse(header);
        assertEquals(ROOT, parsed.root());
        assertNotEquals(CALLER_SEGMENT, parsed.parent());
        assertEquals("1", parsed.sampled());
        assertEquals(header, execution.getTraceHeader());
        List<JsonNode> segments = segmentsOf(ROOT);
        assertEquals(1, segments.size());
        JsonNode segment = segments.get(0);
        assertEquals(parsed.parent(), segment.path("id").asString());
        assertEquals(CALLER_SEGMENT, segment.path("parent_id").asString());
        assertEquals("orders", segment.path("name").asString());
        assertEquals(XraySegmentRecorder.STATE_MACHINE_ORIGIN, segment.path("origin").asString());
        assertEquals(MACHINE_ARN, segment.path("resource_arn").asString());
        assertEquals(ACCOUNT, segment.path("aws").path("account_id").asString());
        assertFalse(segment.has("fault"));
        assertFalse(segment.has("error"));
    }

    @Test
    void anExecutionStartedWithoutAHeaderBeginsATrace() {
        Execution execution = execution("RUNNING");

        traces.begin(execution, stateMachine(true), null);
        execution.setStatus("SUCCEEDED");
        traces.end(execution);

        XRayTraceIds.Header parsed = XRayTraceIds.parse(execution.getTraceHeader());
        assertNotNull(parsed.root());
        List<JsonNode> segments = segmentsOf(parsed.root());
        assertEquals(1, segments.size());
        assertFalse(segments.get(0).has("parent_id"));
    }

    @Test
    void anExecutionStartedOnAThreadInATraceContinuesThatTrace() {
        recorder.makeCurrent(recorder.begin(ACCOUNT, REGION, CALLER_HEADER).orElseThrow());
        Execution execution = execution("RUNNING");
        try {
            traces.begin(execution, stateMachine(true), null);
        } finally {
            recorder.takeCurrent();
        }

        assertEquals(ROOT, XRayTraceIds.parse(execution.getTraceHeader()).root());
    }

    @Test
    void anUnsampledRequestIsNotRecordedAndItsHeaderIsEchoed() {
        String unsampled = "Root=" + ROOT + ";Parent=" + CALLER_SEGMENT + ";Sampled=0";
        Execution execution = execution("RUNNING");

        traces.begin(execution, stateMachine(true), unsampled);
        execution.setStatus("SUCCEEDED");
        traces.end(execution);

        assertNull(traces.header(EXECUTION_ARN));
        assertEquals(unsampled, execution.getTraceHeader());
        assertTrue(segmentsOf(ROOT).isEmpty());
    }

    @ParameterizedTest
    @CsvSource(value = {"false", "null"}, nullValues = "null")
    void aStateMachineWithoutTracingRecordsNothing(Boolean tracing) {
        Execution execution = execution("RUNNING");

        traces.begin(execution, stateMachine(tracing), CALLER_HEADER);
        execution.setStatus("SUCCEEDED");
        traces.end(execution);

        assertNull(traces.header(EXECUTION_ARN));
        assertEquals(CALLER_HEADER, execution.getTraceHeader());
        assertTrue(segmentsOf(ROOT).isEmpty());
    }

    @Test
    void anExecutionWithoutTracingAndWithoutAHeaderHasNone() {
        Execution execution = execution("RUNNING");

        traces.begin(execution, stateMachine(false), null);

        assertNull(execution.getTraceHeader());
        assertNull(traces.header(EXECUTION_ARN));
    }

    @Test
    void nothingIsRecordedWhileXrayIsDisabled() {
        traces = new StepFunctionsTraces(new XraySegmentRecorder(xray, config(false)));
        Execution execution = execution("RUNNING");

        traces.begin(execution, stateMachine(true), CALLER_HEADER);
        execution.setStatus("SUCCEEDED");
        traces.end(execution);

        assertNull(traces.header(EXECUTION_ARN));
        assertTrue(segmentsOf(ROOT).isEmpty());
    }

    @Test
    void nothingIsRecordedWithoutARecorder() {
        traces = new StepFunctionsTraces();
        Execution execution = execution("RUNNING");

        traces.begin(execution, stateMachine(true), CALLER_HEADER);
        execution.setStatus("FAILED");
        traces.end(execution);

        assertNull(traces.header(EXECUTION_ARN));
        assertEquals(CALLER_HEADER, execution.getTraceHeader());
        assertTrue(segmentsOf(ROOT).isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
            "SUCCEEDED, false, false",
            "FAILED, true, false",
            "TIMED_OUT, true, false",
            "ABORTED, false, true"
    })
    void theWayAnExecutionClosedMarksItsSegment(String status, boolean fault, boolean error) {
        Execution execution = execution("RUNNING");
        traces.begin(execution, stateMachine(true), CALLER_HEADER);

        execution.setStatus(status);
        traces.end(execution);

        JsonNode segment = segmentsOf(ROOT).get(0);
        assertEquals(fault, segment.path("fault").asBoolean(false));
        assertEquals(error, segment.path("error").asBoolean(false));
    }

    @Test
    void anExecutionThatIsStillRunningWritesNoSegment() {
        Execution execution = execution("RUNNING");
        traces.begin(execution, stateMachine(true), CALLER_HEADER);

        traces.end(execution);

        assertTrue(segmentsOf(ROOT).isEmpty());
        assertNotNull(traces.header(EXECUTION_ARN));
    }

    @Test
    void anExecutionIsRecordedOnceWhicheverPathReportsItClosed() {
        Execution execution = execution("RUNNING");
        traces.begin(execution, stateMachine(true), CALLER_HEADER);
        execution.setStatus("ABORTED");

        traces.end(execution);
        traces.end(execution);

        assertEquals(1, segmentsOf(ROOT).size());
        assertNull(traces.header(EXECUTION_ARN));
    }

    @Test
    void resettingForgetsTheRunningTraces() {
        Execution execution = execution("RUNNING");
        traces.begin(execution, stateMachine(true), CALLER_HEADER);

        traces.reset();
        execution.setStatus("SUCCEEDED");
        traces.end(execution);

        assertNull(traces.header(EXECUTION_ARN));
        assertTrue(segmentsOf(ROOT).isEmpty());
    }

    @Test
    void anExecutionNobodyHasHeardOfHasNoHeader() {
        assertNull(traces.header("arn:aws:states:us-east-1:000000000000:execution:orders:other"));
        assertNull(traces.header(null));
    }
}
