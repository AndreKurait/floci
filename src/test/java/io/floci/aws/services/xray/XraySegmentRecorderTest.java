package io.floci.aws.services.xray;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.xray.model.Trace;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class XraySegmentRecorderTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROOT = "1-5f3b8a0e-3c9d4d8e9b7a2c1d4e5f6a7b";
    private static final String CALLER_SEGMENT = "53995c3f42cd8ad8";
    private static final String FUNCTION_ARN = "arn:aws:lambda:us-east-1:000000000000:function:orders";

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private XrayService service;
    private XraySegmentRecorder recorder;

    @BeforeEach
    void setUp() {
        service = new XrayService(AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT),
                new XrayGroupService(AccountAwareStorageBackend.inMemory(ACCOUNT)));
        recorder = new XraySegmentRecorder(service, config(true));
    }

    private static EmulatorConfig config(boolean xrayEnabled) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().xray().enabled()).thenReturn(xrayEnabled);
        return config;
    }

    private List<JsonNode> segmentsOf(String traceId) {
        List<JsonNode> segments = new ArrayList<>();
        for (Trace trace : service.batchGetTraces(List.of(traceId), REGION).traces()) {
            for (String document : trace.getDocuments()) {
                segments.add(objectMapper.readTree(document));
            }
        }
        return segments;
    }

    private static JsonNode named(List<JsonNode> segments, String origin) {
        for (JsonNode segment : segments) {
            if (origin.equals(segment.path("origin").asString())) {
                return segment;
            }
        }
        throw new AssertionError("no segment with origin " + origin + " in " + segments);
    }

    private static XraySegmentRecorder.StageRequest stageRequest(int status) {
        return new XraySegmentRecorder.StageRequest("orders-api", "abc123", "prod",
                "arn:aws:apigateway:us-east-1::/restapis/abc123/stages/prod", "9f1c0d44-1111-2222-3333-444455556666",
                "GET", "http://localhost:4566/execute-api/abc123/prod/orders", "curl/8", "10.0.0.1", status);
    }

    @Test
    void beginStartsANewTraceWhenTheRequestCarriesNone() {
        XraySegmentRecorder.Trace trace = recorder.begin(ACCOUNT, REGION, null).orElseThrow();

        assertTrue(trace.traceId().matches("1-[0-9a-f]{8}-[0-9a-f]{24}"), trace.traceId());
        assertTrue(trace.segmentId().matches("[0-9a-f]{16}"), trace.segmentId());
        assertNull(trace.upstreamParentId());
    }

    @Test
    void beginContinuesTheTraceTheRequestNames() {
        XraySegmentRecorder.Trace trace = recorder.begin(ACCOUNT, REGION,
                "Root=" + ROOT + ";Parent=" + CALLER_SEGMENT + ";Sampled=1").orElseThrow();

        assertEquals(ROOT, trace.traceId());
        assertEquals(CALLER_SEGMENT, trace.upstreamParentId());
        assertNotEquals(CALLER_SEGMENT, trace.segmentId());
        assertEquals("Root=" + ROOT + ";Parent=" + trace.segmentId() + ";Sampled=1", trace.header());
    }

    @Test
    void beginRecordsNothingForARequestThatIsNotSampled() {
        assertTrue(recorder.begin(ACCOUNT, REGION, "Root=" + ROOT + ";Sampled=0").isEmpty());
    }

    @Test
    void beginRecordsNothingWhenXrayIsOff() {
        XraySegmentRecorder off = new XraySegmentRecorder(service, config(false));

        assertTrue(off.begin(ACCOUNT, REGION, null).isEmpty());
        assertTrue(off.beginLambda(ACCOUNT, REGION, null).isEmpty());
    }

    @Test
    void aStageSegmentIsReturnedByBatchGetTraces() {
        XraySegmentRecorder.Trace trace = recorder.begin(ACCOUNT, REGION,
                "Root=" + ROOT + ";Parent=" + CALLER_SEGMENT).orElseThrow();

        recorder.recordStage(trace, stageRequest(200));

        List<JsonNode> segments = segmentsOf(ROOT);
        assertEquals(1, segments.size());
        JsonNode stage = segments.get(0);
        assertEquals("orders-api/prod", stage.path("name").asString());
        assertEquals("AWS::ApiGateway::Stage", stage.path("origin").asString());
        assertEquals(trace.segmentId(), stage.path("id").asString());
        assertEquals(CALLER_SEGMENT, stage.path("parent_id").asString());
        assertEquals("arn:aws:apigateway:us-east-1::/restapis/abc123/stages/prod",
                stage.path("resource_arn").asString());
        assertEquals("abc123", stage.path("aws").path("api_gateway").path("rest_api_id").asString());
        assertEquals("prod", stage.path("aws").path("api_gateway").path("stage").asString());
        assertEquals("GET", stage.path("http").path("request").path("method").asString());
        assertEquals(200, stage.path("http").path("response").path("status").asInt());
        assertFalse(stage.has("fault") || stage.has("error") || stage.has("throttle"), stage.toString());
        assertTrue(stage.path("end_time").asDouble() >= stage.path("start_time").asDouble());
    }

    @Test
    void aStageSegmentIsFlaggedByItsStatus() {
        XraySegmentRecorder.Trace serverError = recorder.begin(ACCOUNT, REGION, null).orElseThrow();
        XraySegmentRecorder.Trace clientError = recorder.begin(ACCOUNT, REGION, null).orElseThrow();
        XraySegmentRecorder.Trace throttled = recorder.begin(ACCOUNT, REGION, null).orElseThrow();

        recorder.recordStage(serverError, stageRequest(502));
        recorder.recordStage(clientError, stageRequest(403));
        recorder.recordStage(throttled, stageRequest(429));

        JsonNode fault = segmentsOf(serverError.traceId()).get(0);
        assertTrue(fault.path("fault").asBoolean(), fault.toString());
        assertFalse(fault.has("error"), fault.toString());
        JsonNode error = segmentsOf(clientError.traceId()).get(0);
        assertTrue(error.path("error").asBoolean(), error.toString());
        assertFalse(error.has("throttle"), error.toString());
        JsonNode throttle = segmentsOf(throttled.traceId()).get(0);
        assertTrue(throttle.path("error").asBoolean() && throttle.path("throttle").asBoolean(), throttle.toString());
    }

    @Test
    void aLambdaInvocationWritesTheServiceSegmentAndTheFunctionSegment() {
        XraySegmentRecorder.LambdaInvocation invocation = recorder.beginLambda(ACCOUNT, REGION,
                "Root=" + ROOT + ";Parent=" + CALLER_SEGMENT + ";Sampled=1").orElseThrow();

        recorder.recordLambda(invocation, "orders", FUNCTION_ARN, "4c9b1a2e-0000-1111-2222-333344445555", false);

        List<JsonNode> segments = segmentsOf(ROOT);
        assertEquals(2, segments.size());
        JsonNode service = named(segments, "AWS::Lambda");
        JsonNode function = named(segments, "AWS::Lambda::Function");
        assertEquals("orders", service.path("name").asString());
        assertEquals("orders", function.path("name").asString());
        assertEquals(CALLER_SEGMENT, service.path("parent_id").asString());
        assertEquals(service.path("id").asString(), function.path("parent_id").asString());
        assertEquals(invocation.functionSegmentId(), function.path("id").asString());
        assertEquals(FUNCTION_ARN, function.path("resource_arn").asString());
        assertEquals("4c9b1a2e-0000-1111-2222-333344445555", function.path("aws").path("request_id").asString());
        assertFalse(service.has("fault") || function.has("fault"));
        assertEquals("Root=" + ROOT + ";Parent=" + invocation.functionSegmentId() + ";Sampled=1",
                invocation.header());
    }

    @Test
    void aFunctionErrorFlagsBothLambdaSegments() {
        XraySegmentRecorder.LambdaInvocation invocation = recorder.beginLambda(ACCOUNT, REGION, null).orElseThrow();

        recorder.recordLambda(invocation, "orders", FUNCTION_ARN, "req-1", true);

        List<JsonNode> segments = segmentsOf(invocation.trace().traceId());
        assertTrue(named(segments, "AWS::Lambda").path("fault").asBoolean());
        assertTrue(named(segments, "AWS::Lambda::Function").path("fault").asBoolean());
    }

    @Test
    void aFunctionCalledInsideATracedStageJoinsItsTrace() {
        XraySegmentRecorder.Trace stage = recorder.begin(ACCOUNT, REGION, null).orElseThrow();
        recorder.makeCurrent(stage);

        XraySegmentRecorder.LambdaInvocation invocation = recorder.beginLambda(ACCOUNT, REGION, null).orElseThrow();
        recorder.recordLambda(invocation, "orders", FUNCTION_ARN, "req-1", false);
        Optional<XraySegmentRecorder.Trace> taken = recorder.takeCurrent();
        recorder.recordStage(taken.orElseThrow(), stageRequest(200));

        assertEquals(stage.traceId(), invocation.trace().traceId());
        List<JsonNode> segments = segmentsOf(stage.traceId());
        assertEquals(3, segments.size());
        assertEquals(stage.segmentId(), named(segments, "AWS::Lambda").path("parent_id").asString());
        assertFalse(named(segments, "AWS::ApiGateway::Stage").has("parent_id"));
    }

    @Test
    void takeCurrentEndsTheTraceOfTheThread() {
        recorder.makeCurrent(recorder.begin(ACCOUNT, REGION, null).orElseThrow());

        assertTrue(recorder.takeCurrent().isPresent());
        assertTrue(recorder.takeCurrent().isEmpty());
        XraySegmentRecorder.LambdaInvocation alone = recorder.beginLambda(ACCOUNT, REGION, null).orElseThrow();
        assertNull(alone.trace().upstreamParentId());
    }

    @Test
    void aTraceIsKeptInTheAccountAndRegionOfTheTracedService() {
        XraySegmentRecorder.Trace trace = recorder.begin(ACCOUNT, "eu-west-1", null).orElseThrow();

        recorder.recordStage(trace, stageRequest(200));

        assertTrue(service.batchGetTraces(List.of(trace.traceId()), REGION).traces().isEmpty());
        assertEquals(1, service.batchGetTraces(List.of(trace.traceId()), "eu-west-1").traces().size());
    }
}
