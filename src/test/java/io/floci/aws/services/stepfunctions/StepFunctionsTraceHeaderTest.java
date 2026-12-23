package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import jakarta.ws.rs.core.HttpHeaders;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The {@code X-Amzn-Trace-Id} header of a StartExecution or StartSyncExecution call is the execution's trace header
 * when the body names none.
 */
class StepFunctionsTraceHeaderTest {

    private static final String HEADER = "Root=1-5f3b8a0e-3c9d4d8e9b7a2c1d4e5f6a7b;Parent=53995c3f42cd8ad8;Sampled=1";
    private static final String BODY_HEADER = "Root=1-5f3b8a0e-aaaaaaaaaaaaaaaaaaaaaaaa;Parent=1111111111111111;Sampled=1";

    private static HttpHeaders carrying(String value) {
        HttpHeaders headers = mock(HttpHeaders.class);
        when(headers.getHeaderString("X-Amzn-Trace-Id")).thenReturn(value);
        return headers;
    }

    private static ObjectNode request() {
        return JacksonConfig.jsonMapper().createObjectNode().put("stateMachineArn", "arn").put("input", "{}");
    }

    @Test
    void theHeaderOfAStartExecutionCallBecomesItsTraceHeader() {
        ObjectNode request = request();

        JsonNode result = StepFunctionsJsonHandler.withTraceHeader("StartExecution", request, carrying(HEADER));

        assertEquals(HEADER, result.path("traceHeader").asString());
        assertEquals("arn", result.path("stateMachineArn").asString());
        assertEquals("{}", result.path("input").asString());
    }

    @Test
    void theHeaderOfAStartSyncExecutionCallBecomesItsTraceHeader() {
        JsonNode result = StepFunctionsJsonHandler.withTraceHeader("StartSyncExecution", request(), carrying(HEADER));

        assertEquals(HEADER, result.path("traceHeader").asString());
    }

    @Test
    void theRequestItWasGivenIsLeftAsItWas() {
        ObjectNode request = request();

        JsonNode result = StepFunctionsJsonHandler.withTraceHeader("StartExecution", request, carrying(HEADER));

        assertNotSame(request, result);
        assertFalse(request.has("traceHeader"));
    }

    @Test
    void aTraceHeaderInTheBodyWins() {
        ObjectNode request = request().put("traceHeader", BODY_HEADER);

        JsonNode result = StepFunctionsJsonHandler.withTraceHeader("StartExecution", request, carrying(HEADER));

        assertSame(request, result);
        assertEquals(BODY_HEADER, result.path("traceHeader").asString());
    }

    @Test
    void aBlankTraceHeaderInTheBodyNamesNone() {
        ObjectNode request = request().put("traceHeader", "");

        JsonNode result = StepFunctionsJsonHandler.withTraceHeader("StartExecution", request, carrying(HEADER));

        assertEquals(HEADER, result.path("traceHeader").asString());
    }

    @Test
    void aCallWithoutTheHeaderIsUnchanged() {
        ObjectNode request = request();

        assertSame(request, StepFunctionsJsonHandler.withTraceHeader("StartExecution", request, carrying(null)));
        assertSame(request, StepFunctionsJsonHandler.withTraceHeader("StartExecution", request, carrying("  ")));
        assertSame(request, StepFunctionsJsonHandler.withTraceHeader("StartExecution", request, null));
    }

    @Test
    void anotherOperationIsUnchanged() {
        ObjectNode request = request();

        assertSame(request, StepFunctionsJsonHandler.withTraceHeader("DescribeExecution", request, carrying(HEADER)));
    }

    @Test
    void aMissingRequestStaysMissing() {
        assertNull(StepFunctionsJsonHandler.withTraceHeader("StartExecution", null, carrying(HEADER)));
    }
}
