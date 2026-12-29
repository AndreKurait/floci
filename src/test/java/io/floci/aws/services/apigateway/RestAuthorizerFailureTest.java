package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.services.apigateway.model.Authorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RestAuthorizerFailureTest extends RestExecuteFixture {

    private Authorizer authorizer;

    @BeforeEach
    void askAnAuthorizer() {
        authorizer = tokenAuthorizer(FUNCTION, "0");
        functionAnswers(ALLOWED_BY_AUTHORIZER);
        integration.setType("MOCK");
        integration.setRequestTemplates(Map.of("application/json", "{\"statusCode\":200}"));
        integration.setCredentials(null);
        callers = mock(CallerCallAuthorizer.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"service-policy", "service-invocation", "credential-invocation"})
    void unexpectedAuthorizerFailureRetainsOriginalCause(String failureStage) {
        RuntimeException cause = new IllegalStateException("authorizer transport cause");
        RuntimeException failure = new IllegalStateException("authorizer failure detail", cause);
        if ("credential-invocation".equals(failureStage)) {
            authorizer.setAuthorizerCredentials("arn:aws:iam::" + OWNER + ":role/authorizer");
            when(roles.authorizeWithoutSourceContext(anyString(), anyString(), anyString(), anyString(),
                    anyString(), anyString())).thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        } else {
            authorizer.setAuthorizerCredentials(null);
            when(direct.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        }
        if ("service-policy".equals(failureStage)) {
            when(direct.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                    .thenThrow(failure);
        } else {
            when(lambda.invokeTarget(anyString(), anyString(), any(byte[].class), any())).thenThrow(failure);
        }
        List<LogRecord> records = LogCapture.captureFromThisThread(ApiGatewayExecuteController.class,
                () -> assertEquals(500, invoke()));
        verify(lambda, times("service-policy".equals(failureStage) ? 0 : 1)).invokeTarget(
                eq("us-east-1"), eq(FUNCTION), any(byte[].class), eq(InvocationType.RequestResponse));
        LogRecord warning = records.stream().filter(record -> "Authorizer failure: {0}".equals(record.getMessage()))
                .findFirst().orElseThrow();
        assertArrayEquals(new Object[]{failure.getMessage()}, warning.getParameters());
        assertSame(failure, warning.getThrown());
        assertSame(cause, warning.getThrown().getCause());
    }

    @Test
    void modeledPermissionDenialDoesNotLogUnexpectedAuthorizerFailure() {
        authorizer.setAuthorizerCredentials(null);
        when(direct.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);
        List<LogRecord> records = LogCapture.captureFromThisThread(ApiGatewayExecuteController.class,
                () -> assertEquals(500, invoke()));
        verifyNoInteractions(lambda);
        assertTrue(records.stream().noneMatch(record -> "Authorizer failure: {0}".equals(record.getMessage())));
    }

    @ParameterizedTest
    @CsvSource({"tok.*,TOKEN,200", "ken,TOKEN,401", "[,TOKEN,401", "ken,REQUEST,200"})
    void aTokenThatDoesNotMatchTheValidationExpressionNeverReachesTheFunction(String expression, String type,
                                                                              int status) {
        authorizer.setType(type);
        authorizer.setIdentityValidationExpression(expression);
        when(direct.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        assertEquals(status, invoke());
        verify(lambda, times(status == 200 ? 1 : 0)).invokeTarget(anyString(), anyString(), any(byte[].class), any());
    }
}
