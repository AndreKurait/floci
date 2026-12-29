package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.apigatewayv2.model.Authorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testutil.LogCapture;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HttpAuthorizerPermissionTest extends HttpExecuteFixture {

    private static final String BACKEND = "arn:aws:lambda:us-east-1:000000000000:function:backend";
    private static final String AUTHORIZER = "arn:aws:lambda:us-west-2:444455556666:function:authorizer:live";

    private final Authorizer authorizer = new Authorizer();
    private String policy;

    @BeforeEach
    void askTheFunctionsPolicies() {
        account = "000000000000";
        direct = new ServiceCallAuthorizer(config, evaluator, instance(provider));
        when(provider.getResourcePolicies("lambda", BACKEND)).thenReturn(List.of(
                new ResourcePolicyProvider.ResourcePolicy("""
                        {"Statement":{"Effect":"Allow","Principal":{"Service":"apigateway.amazonaws.com"},
                        "Action":"lambda:InvokeFunction","Resource":"arn:aws:lambda:us-east-1:000000000000:function:backend",
                        "Condition":{"StringEquals":{"AWS:SourceAccount":"000000000000",
                        "AWS:SourceArn":"arn:aws:execute-api:us-east-1:000000000000:api/test/GET/items"}}}}
                        """, "000000000000")));
        when(provider.getResourcePolicies("lambda", AUTHORIZER)).thenAnswer(call -> policy == null ? List.of()
                : List.of(new ResourcePolicyProvider.ResourcePolicy(policy, "444455556666")));
        when(lambda.invokeTarget(eq("us-east-1"), eq(BACKEND), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    JsonNode event = mapper.readTree((byte[]) invocation.getArgument(2));
                    assertEquals(7, event.at("/requestContext/authorizer/lambda/tenant/id").asInt());
                    return result("{\"statusCode\":200,\"body\":\"allowed\"}");
                });
        integration.setIntegrationUri(BACKEND);
        integration.setCredentialsArn(null);
        authorizer.setAuthorizerId("auth");
        authorizer.setAuthorizerType("REQUEST");
        authorizer.setAuthorizerUri(AUTHORIZER);
        route.setAuthorizationType("CUSTOM");
        route.setAuthorizerId("auth");
        when(gateway.getAuthorizer("us-east-1", "api", "auth")).thenReturn(authorizer);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.0", "2.0", "simple"})
    void missingPermissionPreventsInvocation(String version) {
        assertEquals(500, invoke(version));
        verifyNoInteractions(lambda);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.0", "2.0", "simple"})
    void qualifiedForeignGrantThenRevocation(String version) {
        policy = grant();
        assertEquals(200, invoke(version));
        policy = null;
        assertEquals(500, invoke(version));
        verify(lambda, times(1)).invokeTarget(eq("us-east-1"),
                eq(AUTHORIZER),
                any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @ParameterizedTest
    @ValueSource(strings = {"principal", "account", "api", "authorizer", "region", "qualifier", "deny"})
    void mismatchedPermissionPreventsInvocation(String mismatch) {
        policy = switch (mismatch) {
            case "principal" -> grant().replace("apigateway.amazonaws.com", "sns.amazonaws.com");
            case "account" -> grant().replace("AWS:SourceAccount\":\"000000000000", "AWS:SourceAccount\":\"999900001111");
            case "api" -> grant().replace("api/authorizers", "other/authorizers");
            case "authorizer" -> grant().replace("authorizers/auth", "authorizers/other");
            case "region" -> grant().replace("execute-api:us-west-2", "execute-api:us-east-1");
            case "qualifier" -> grant().replace("authorizer:live", "authorizer:other");
            case "deny" -> grant().replace("\"Effect\":\"Allow\"", "\"Effect\":\"Deny\"");
            default -> throw new AssertionError(mismatch);
        };
        assertEquals(500, invoke("2.0"));
        verifyNoInteractions(lambda);
    }

    @Test
    void disabledIamPreservesInvocation() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        assertEquals(200, invoke("2.0"));
    }

    @Test
    void configuredRoleDenialStopsInvocation() {
        authorizer.setAuthorizerCredentialsArn("arn:aws:iam::000000000000:role/authorizer");
        roleDecides(IamPolicyEvaluator.Decision.DENY);
        assertEquals(500, invoke("2.0"));
        verifyNoInteractions(lambda);
    }

    @Test
    void missingIdentityStillPrecedesPermission() {
        authorizer.setIdentitySource(List.of("$request.header.Authorization"));
        assertEquals(401, invoke("2.0"));
        verifyNoInteractions(lambda);
    }

    @ParameterizedTest
    @ValueSource(strings = {"service-policy", "service-invocation", "credential-invocation"})
    void unexpectedInvocationFailureRetainsOriginalCause(String stage) {
        RuntimeException cause = new IllegalStateException("transport cause");
        RuntimeException failure = new IllegalStateException("authorizer failure", cause);
        direct = mock(ServiceCallAuthorizer.class);
        when(direct.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        if ("service-policy".equals(stage)) {
            when(direct.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                    .thenThrow(failure);
        } else {
            when(lambda.invokeTarget(anyString(), anyString(), any(byte[].class), any())).thenThrow(failure);
        }
        if ("credential-invocation".equals(stage)) {
            roleDecides(IamPolicyEvaluator.Decision.ALLOW);
            authorizer.setAuthorizerCredentialsArn("arn:aws:iam::000000000000:role/authorizer");
        }
        List<LogRecord> records = captureFailure("2.0", false);
        verifyAuthorizerInvocations("service-policy".equals(stage) ? 0 : 1);
        assertWarning(records, "Lambda REQUEST authorizer invocation failed for API {0}: {1}", failure);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.0", "2.0"})
    void responseParsingFailureRetainsOriginalCause(String version) throws Exception {
        policy = grant();
        mapper = spy(JacksonConfig.jsonMapper());
        byte[] invalidPayload = "invalid response".getBytes(StandardCharsets.UTF_8);
        RuntimeException cause = new IllegalStateException("decoder cause");
        RuntimeException failure = new JacksonException("response decode failed", cause) { };
        doThrow(failure).when(mapper).readTree(same(invalidPayload));
        when(lambda.invokeTarget(eq("us-east-1"),
                eq(AUTHORIZER),
                any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, null, invalidPayload, null, "request"));
        List<LogRecord> records = captureFailure(version, "2.0".equals(version));
        verify(mapper).readTree(same(invalidPayload));
        verifyAuthorizerInvocations(1);
        assertWarning(records, "Failed to parse authorizer response for API {0}: {1}", failure);
    }

    @Test
    void modeledDenialDoesNotLogUnexpectedFailure() {
        List<LogRecord> records = captureFailure("2.0", false);
        verifyNoInteractions(lambda);
        assertTrue(records.stream().noneMatch(record -> record.getMessage().contains("failed")
                || record.getMessage().startsWith("Failed to parse")));
    }

    private List<LogRecord> captureFailure(String version, boolean simpleResponses) {
        answerAs(version, simpleResponses);
        return LogCapture.captureFromThisThread(ApiGatewayExecuteController.class, () -> {
            try (Response response = call()) {
                assertEquals(500, response.getStatus());
                assertTrue(response.getEntity().toString().contains("Internal Server Error"));
            }
        });
    }

    private void verifyAuthorizerInvocations(int count) {
        verify(lambda, times(count)).invokeTarget(eq("us-east-1"),
                eq(AUTHORIZER),
                any(byte[].class), eq(InvocationType.RequestResponse));
        verifyNoMoreInteractions(lambda);
    }

    private static void assertWarning(List<LogRecord> records, String template, RuntimeException failure) {
        LogRecord warning = records.stream().filter(record -> template.equals(record.getMessage()))
                .findFirst().orElseThrow();
        assertArrayEquals(new Object[]{"api", failure.getMessage()}, warning.getParameters());
        assertSame(failure, warning.getThrown());
        assertSame(failure.getCause(), warning.getThrown().getCause());
    }

    private void roleDecides(IamPolicyEvaluator.Decision decision) {
        when(roles.authorizeWithoutSourceContext(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString())).thenReturn(decision);
    }

    private void answerAs(String version, boolean simpleResponses) {
        authorizer.setAuthorizerPayloadFormatVersion(version);
        authorizer.setEnableSimpleResponses(simpleResponses);
    }

    private int invoke(String version) {
        boolean simple = "simple".equals(version);
        String context = "\"context\":{\"tenant\":{\"id\":7}}";
        String payload = simple ? "{\"isAuthorized\":true," + context + "}"
                : "{\"principalId\":\"user\",\"policyDocument\":{\"Version\":\"2012-10-17\","
                + "\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"execute-api:Invoke\",\"Resource\":\"*\"}]},"
                + context + "}";
        when(lambda.invokeTarget(eq("us-east-1"), eq(AUTHORIZER), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenReturn(result(payload));
        answerAs(simple ? "2.0" : version, simple);
        return invoke();
    }

    @Override
    Response call() {
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/api/test/items"));
        return controller().handleGet(headers, uri, "api", "test", "items");
    }

    private static String grant() {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"apigateway.amazonaws.com"},"Action":"lambda:InvokeFunction",
                "Resource":"arn:aws:lambda:us-west-2:444455556666:function:authorizer:live",
                "Condition":{"StringEquals":{
                "AWS:SourceArn":"arn:aws:execute-api:us-west-2:000000000000:api/authorizers/auth",
                "AWS:SourceAccount":"000000000000"}}}]}
                """;
    }
}
