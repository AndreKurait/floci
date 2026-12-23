package io.floci.aws.services.stepfunctions;

import io.floci.aws.services.lambda.LambdaExecutorService;
import io.floci.aws.services.lambda.LambdaFunctionStore;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The {@code aws-sdk:lambda:invoke} task, on the real Step Functions service and executor over a mocked Lambda: it
 * invokes the function the optimized {@code lambda:invoke} task does, and answers with the Invoke response of the
 * API, whose payload is a string.
 */
@Timeout(60)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class StepFunctionsSdkLambdaInvokeTest {

    private static final String FUNCTION_NAME = "orders-fn";
    private static final String FUNCTION_ARN =
            "arn:aws:lambda:%s:%s:function:%s".formatted(StepFunctionsTimeline.REGION, StepFunctionsTimeline.ACCOUNT,
                    FUNCTION_NAME);
    private static final String OTHER_REGION_ARN =
            "arn:aws:lambda:eu-west-3:%s:function:%s".formatted(StepFunctionsTimeline.ACCOUNT, FUNCTION_NAME);

    private LambdaExecutorService lambdaExecutor;
    private LambdaFunction function;
    private StepFunctionsTimeline sfn;

    @BeforeEach
    void setUp() {
        lambdaExecutor = mock(LambdaExecutorService.class);
        function = new LambdaFunction();
        function.setFunctionName(FUNCTION_NAME);
        function.setFunctionArn(FUNCTION_ARN);
        LambdaFunctionStore functionStore = mock(LambdaFunctionStore.class);
        when(functionStore.get(StepFunctionsTimeline.REGION, FUNCTION_NAME)).thenReturn(Optional.of(function));
        sfn = new StepFunctionsTimeline(new StepFunctionsTraces(), lambdaExecutor, functionStore);
    }

    @AfterEach
    void stopWorkers() {
        sfn.close();
    }

    private void functionAnswers(String functionError, String payload) {
        when(lambdaExecutor.invoke(eq(function), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, functionError, payload.getBytes(StandardCharsets.UTF_8), null,
                        "request-id"));
    }

    private JsonNode run(String functionName, String payloadMember) {
        String definition = """
                {"StartAt": "Call", "States": {"Call": {"Type": "Task", "Resource": "arn:aws:states:::aws-sdk:lambda:invoke",
                "Parameters": {"FunctionName": "%s"%s}, "End": true}}}
                """.formatted(functionName, payloadMember);
        String machine = sfn.createStateMachine("calls", definition);
        return sfn.awaitEnded(sfn.startExecution(machine, "{}"));
    }

    private byte[] sentToTheFunction() {
        ArgumentCaptor<byte[]> sent = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaExecutor).invoke(eq(function), sent.capture(), eq(InvocationType.RequestResponse));
        return sent.getValue();
    }

    @Test
    void theTaskAnswersWithTheInvokeResponseWhosePayloadIsAString() {
        functionAnswers(null, "{\"ok\":true}");

        JsonNode described = run(FUNCTION_ARN, ", \"Payload\": {\"in\": 1}");

        assertEquals("SUCCEEDED", described.path("status").asString());
        JsonNode output = sfn.mapper().readTree(described.path("output").asString());
        assertEquals("$LATEST", output.path("ExecutedVersion").asString());
        assertEquals(200, output.path("StatusCode").asInt());
        assertTrue(output.path("Payload").isString());
        assertEquals("{\"ok\":true}", output.path("Payload").asString());
        assertFalse(output.has("FunctionError"));
        assertEquals(3, output.size());
    }

    @Test
    void anObjectPayloadIsSentAsItsJson() {
        functionAnswers(null, "{}");

        run(FUNCTION_ARN, ", \"Payload\": {\"in\": 1}");

        assertEquals("{\"in\":1}", new String(sentToTheFunction(), StandardCharsets.UTF_8));
    }

    @Test
    void aStringPayloadIsSentAsTheBlobItIs() {
        functionAnswers(null, "{}");

        run(FUNCTION_ARN, ", \"Payload\": \"{\\\"in\\\":1}\"");

        assertEquals("{\"in\":1}", new String(sentToTheFunction(), StandardCharsets.UTF_8));
    }

    @Test
    void aTaskWithoutAPayloadSendsAnEmptyObject() {
        functionAnswers(null, "{}");

        run(FUNCTION_ARN, "");

        assertEquals("{}", new String(sentToTheFunction(), StandardCharsets.UTF_8));
    }

    @Test
    void aFunctionThatFailedIsAnAnswerWithItsFunctionErrorAndNotAFailedTask() {
        functionAnswers("Unhandled", "{\"errorMessage\":\"boom\"}");

        JsonNode described = run(FUNCTION_ARN, ", \"Payload\": {}");

        assertEquals("SUCCEEDED", described.path("status").asString());
        JsonNode output = sfn.mapper().readTree(described.path("output").asString());
        assertEquals("Unhandled", output.path("FunctionError").asString());
        assertEquals("{\"errorMessage\":\"boom\"}", output.path("Payload").asString());
        assertEquals(200, output.path("StatusCode").asInt());
    }

    @Test
    void aFunctionNamedByItsNameIsInvokedInTheRegionOfTheStateMachine() {
        functionAnswers(null, "{}");

        JsonNode described = run(FUNCTION_NAME, ", \"Payload\": {}");

        assertEquals("SUCCEEDED", described.path("status").asString());
    }

    @Test
    void aFunctionArnOfAnotherRegionFailsTheTaskAsTheApiRefusesIt() {
        JsonNode described = run(OTHER_REGION_ARN, ", \"Payload\": {}");

        assertEquals("FAILED", described.path("status").asString());
        assertEquals("Lambda.InvalidParameterValueException", described.path("error").asString());
    }
}
