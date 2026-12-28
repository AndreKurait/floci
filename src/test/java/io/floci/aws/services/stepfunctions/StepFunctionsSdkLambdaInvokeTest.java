package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsException;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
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
        return runTask("aws-sdk:lambda:invoke", functionName, payloadMember);
    }

    private JsonNode runTask(String integration, String functionName, String payloadMember) {
        String definition = """
                {"StartAt": "Call", "States": {"Call": {"Type": "Task", "Resource": "arn:aws:states:::%s",
                "Parameters": {"FunctionName": "%s"%s}, "End": true}}}
                """.formatted(integration, functionName, payloadMember);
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

    private void invokeForTaskAnswers(InvocationType type, boolean logTail, int status, String logResult) {
        when(lambdaExecutor.invokeForTask(eq(function), any(byte[].class), eq(type), isNull(), any(), any(),
                eq(logTail), isNull())).thenReturn(
                        new InvokeResult(status, null, new byte[0], logResult, "request-id"));
    }

    @Test
    void anEventInvocationIsAnAsynchronousOneAnsweredWithTheEmptyPayloadOfItsAcceptance() {
        invokeForTaskAnswers(InvocationType.Event, false, 202, null);

        JsonNode described = run(FUNCTION_ARN, ", \"Payload\": {}, \"InvocationType\": \"Event\"");

        assertEquals("SUCCEEDED", described.path("status").asString());
        JsonNode output = sfn.mapper().readTree(described.path("output").asString());
        assertEquals(202, output.path("StatusCode").asInt());
        assertEquals("", output.path("Payload").asString());
        assertEquals("$LATEST", output.path("ExecutedVersion").asString());
        assertEquals(3, output.size());
    }

    @Test
    void aDryRunInvocationIsAnsweredWithItsStatusCodeAndNoPayload() {
        invokeForTaskAnswers(InvocationType.DryRun, false, 204, null);

        JsonNode described = run(FUNCTION_ARN, ", \"Payload\": {}, \"InvocationType\": \"DryRun\"");

        JsonNode output = sfn.mapper().readTree(described.path("output").asString());
        assertEquals(204, output.path("StatusCode").asInt());
        assertEquals("", output.path("Payload").asString());
    }

    @Test
    void aLogTypeOfTailAsksForTheLogAndTheAnswerCarriesItAsLogResult() {
        invokeForTaskAnswers(InvocationType.RequestResponse, true, 200, "bG9n");

        JsonNode described = run(FUNCTION_ARN, ", \"Payload\": {}, \"LogType\": \"Tail\"");

        JsonNode output = sfn.mapper().readTree(described.path("output").asString());
        assertEquals("bG9n", output.path("LogResult").asString());
        assertEquals(4, output.size());
    }

    @Test
    void aLogTypeOtherThanTailAsksForNoLog() {
        functionAnswers(null, "{}");

        JsonNode described = run(FUNCTION_ARN, ", \"Payload\": {}, \"LogType\": \"None\"");

        JsonNode output = sfn.mapper().readTree(described.path("output").asString());
        assertFalse(output.has("LogResult"));
        assertEquals(3, output.size());
    }

    @Test
    void aClientContextIsPassedOnAsTheRequestCarriesIt() {
        invokeForTaskAnswers(InvocationType.RequestResponse, false, 200, null);
        ArgumentCaptor<String> context = ArgumentCaptor.forClass(String.class);

        run(FUNCTION_ARN, ", \"Payload\": {}, \"ClientContext\": \"eyJjdXN0b20iOnt9fQ==\"");

        verify(lambdaExecutor).invokeForTask(eq(function), any(byte[].class), eq(InvocationType.RequestResponse),
                isNull(), context.capture(), any(), eq(false), isNull());
        assertEquals("eyJjdXN0b20iOnt9fQ==", context.getValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws-sdk:lambda:invoke", "lambda:invoke"})
    void aTenantIdIsPassedOnAsTheTenantOfTheInvocation(String integration) {
        when(lambdaExecutor.invokeForTask(eq(function), any(byte[].class), eq(InvocationType.RequestResponse),
                isNull(), isNull(), any(), eq(false), eq("acme"))).thenReturn(new InvokeResult(200, null,
                "{\"ok\":true}".getBytes(StandardCharsets.UTF_8), null, "request-id"));

        JsonNode described = runTask(integration, FUNCTION_ARN, ", \"Payload\": {}, \"TenantId\": \"acme\"");

        assertEquals("SUCCEEDED", described.path("status").asString());
    }

    @Test
    void aClientContextTheApiRefusesFailsTheTaskWithItsError() {
        when(lambdaExecutor.invokeForTask(eq(function), any(byte[].class), eq(InvocationType.RequestResponse),
                isNull(), any(), any(), eq(false), isNull())).thenThrow(new AwsException(
                "InvalidRequestContentException",
                "Could not parse the client context: it must be base64-encoded JSON.", 400));

        JsonNode described = run(FUNCTION_ARN, ", \"Payload\": {}, \"ClientContext\": \"not base64 json\"");

        assertEquals("FAILED", described.path("status").asString());
        assertEquals("Lambda.InvalidRequestContentException", described.path("error").asString());
    }

    @Test
    void anInvocationTypeTheApiDoesNotKnowIsASynchronousOne() {
        functionAnswers(null, "{}");

        JsonNode described = run(FUNCTION_ARN, ", \"Payload\": {}, \"InvocationType\": \"Later\"");

        assertEquals(200, sfn.mapper().readTree(described.path("output").asString()).path("StatusCode").asInt());
    }

    @Test
    void theOptimizedIntegrationReadsInvocationTypeAndClientContextAndNotLogType() {
        invokeForTaskAnswers(InvocationType.Event, false, 202, null);

        JsonNode described = runTask("lambda:invoke", FUNCTION_ARN,
                ", \"Payload\": {}, \"InvocationType\": \"Event\", \"LogType\": \"Tail\"");

        assertEquals("SUCCEEDED", described.path("status").asString());
        JsonNode output = sfn.mapper().readTree(described.path("output").asString());
        assertEquals(202, output.path("StatusCode").asInt());
        assertTrue(output.path("Payload").isString());
        assertEquals("", output.path("Payload").asString());
        assertFalse(output.has("LogResult"));
    }

    @Test
    void theOptimizedIntegrationRunsASynchronousInvocationWithItsLogTypeIgnored() {
        functionAnswers(null, "{\"ok\":true}");

        JsonNode described = runTask("lambda:invoke", FUNCTION_ARN, ", \"Payload\": {}, \"LogType\": \"Tail\"");

        JsonNode output = sfn.mapper().readTree(described.path("output").asString());
        assertTrue(output.path("Payload").path("ok").asBoolean());
        assertFalse(output.has("LogResult"));
    }
}
