package io.floci.aws.services.lambda;

import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@QuarkusTest
class LambdaInvokeLogTailIntegrationTest {

    @InjectMock
    LambdaService lambdaService;

    @ParameterizedTest
    @ValueSource(strings = {"RequestResponse", "default"})
    void aSynchronousTailRequestReturnsTheEncodedHeader(String invocationType) {
        when(lambdaService.invoke(any(), any(), any(), any(), any(), any(), any(), any(), eq(true)))
                .thenReturn(result(200, "aGVsbG8K"));

        given()
                .header("X-Amz-Invocation-Type", "default".equals(invocationType) ? "" : invocationType)
                .header("X-Amz-Log-Type", "Tail")
                .body("{}")
        .when()
                .post("/2015-03-31/functions/log-tail/invocations")
        .then()
                .statusCode(200)
                .header("X-Amz-Log-Result", equalTo("aGVsbG8K"));

        verify(lambdaService).invoke(any(), eq("log-tail"), any(), any(),
                eq(InvocationType.RequestResponse), any(), any(), any(), eq(true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Event", "DryRun"})
    void nonSynchronousInvocationsIgnoreTail(String invocationType) {
        int status = "Event".equals(invocationType) ? 202 : 204;
        when(lambdaService.invoke(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(result(status, "should-not-be-exposed"));

        given()
                .header("X-Amz-Invocation-Type", invocationType)
                .header("X-Amz-Log-Type", "Tail")
                .body("{}")
        .when()
                .post("/2015-03-31/functions/log-tail/invocations")
        .then()
                .statusCode(status)
                .header("X-Amz-Log-Result", nullValue());
    }

    /**
     * As aws-emulator-evaluation-suite records them: invoke-unknown-invocation-type-rejected,
     * batch-diag-submit-wrapper-function-handle-mistakes (the lower-case value) and
     * invoke-with-unknown-log-type-rejected-and-runs-no-handler.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            X-Amz-Invocation-Type | Nope            | invocationType | [DryRun, RequestResponse, Event]
            X-Amz-Invocation-Type | requestresponse | invocationType | [DryRun, RequestResponse, Event]
            X-Amz-Log-Type        | Full            | logType        | [Tail, None]
            X-Amz-Log-Type        | tail            | logType        | [Tail, None]
            """)
    void aTypeOutsideItsValuesIsRefusedAndNothingRuns(String header, String value, String field, String allowed) {
        given().header(header, value).body("{}")
        .when().post("/2015-03-31/functions/my-fn/invocations")
        .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value '" + value + "' at '" + field
                        + "' failed to satisfy constraint: Member must satisfy enum value set: " + allowed));

        assertNothingInvoked();
    }

    @Test
    void anUnknownInvocationTypeIsReportedBeforeThePayloadSize() {
        given().header("X-Amz-Invocation-Type", "Nope").body(new byte[6 * 1024 * 1024 + 1])
        .when().post("/2015-03-31/functions/my-fn/invocations")
        .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));

        assertNothingInvoked();
    }

    private void assertNothingInvoked() {
        verify(lambdaService, never()).invoke(any(), any(), any(), any(), any(), any(), any(), any());
        verify(lambdaService, never()).invoke(any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());
    }

    private static InvokeResult result(int status, String logs) {
        return new InvokeResult(status, null, "{}".getBytes(StandardCharsets.UTF_8), logs, "request-id");
    }
}
