package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.apigateway.model.RequestValidator;
import io.floci.aws.services.apigateway.model.TestInvokeMethodResult;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RestIntegrationCallerTest extends RestExecuteFixture implements IntegrationCallerContract {

    @BeforeEach
    void useTheRealIntegrationGate() {
        when(config.services().apigateway().vtlMaxLoops()).thenReturn(10_000);
        when(config.services().apigateway().vtlMaxOutputChars()).thenReturn(1_048_576);
        when(config.services().apigateway().vtlTimeoutMillis()).thenReturn(5_000L);
        templates = new VtlTemplateEngine(mapper, config);
        integrations = spy(new ApiGatewayIntegrationAuthorizer(config, direct, null, null, null, null));
    }

    @Override
    public ExecuteApiFixture api() {
        return this;
    }

    @Override
    public void target(String function) {
        integration.setUri(function);
    }

    @Override
    public void credentials(String credentials) {
        integration.setCredentials(credentials);
    }

    @Override
    public void requireIam() {
        method.setAuthorizationType("AWS_IAM");
    }

    @Test
    @Override
    public void literalStarIsAnUnnamedRoleAndNotTheCallerPassthrough() {
        doReturn(true).when(integrations).mayInvokeFunction(any(), any(), any(), any(), any(), anyBoolean());
        IntegrationCallerContract.super.literalStarIsAnUnnamedRoleAndNotTheCallerPassthrough();
    }

    @ParameterizedTest
    @CsvSource({"AWS,false", "AWS,true", "AWS_PROXY,false", "AWS_PROXY,true"})
    void upstreamGateDenialStopsBothLambdaIntegrationModes(String type, boolean registeredSessions) {
        doReturn(registeredSessions).when(integrations).evaluatesRegisteredRoleSessions();
        integration.setType(type);
        integration.setUri(invocationOf(FUNCTION));
        doReturn(false).when(integrations).mayInvokeFunction(
                any(), any(), any(), any(), any(), anyBoolean());

        assertEquals(500, invoke());
        verify(lambda, never()).invokeTarget(anyString(), anyString(), any(byte[].class), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS", "AWS_PROXY"})
    void foreignCallerSentinelCannotReuseAnExecutionRoleDecision(String type) {
        integration.setType(type);
        integration.setUri(invocationOf(FUNCTION));
        String credentials = "arn:aws-cn:iam::*:user/*";
        integration.setCredentials(credentials);
        doReturn(true).when(integrations).evaluatesRegisteredRoleSessions();
        doReturn(true).when(integrations).mayInvokeFunction(
                any(), any(), any(), any(), any(), anyBoolean());
        when(roles.authorizeWithoutSourceContext("apigateway", credentials, "lambda:InvokeFunction", FUNCTION,
                OWNER, "aws")).thenReturn(Decision.DENY);

        assertEquals(500, invoke());
        verify(roles).authorizeWithoutSourceContext("apigateway", credentials, "lambda:InvokeFunction", FUNCTION,
                OWNER, "aws");
        verify(lambda, never()).invokeTarget(anyString(), anyString(), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"AWS,ALLOW,200", "AWS,DENY,500", "AWS_PROXY,ALLOW,200", "AWS_PROXY,DENY,500"})
    void unsignedNoneRouteUsesOnlyTheBackendServicePolicy(String type, Decision policy, int expectedStatus) {
        integration.setType(type);
        integration.setUri(invocationOf(FUNCTION));
        signatureFails(ExecuteApiSigV4Authorizer.Failure.MISSING);
        when(direct.authorize(eq("apigateway"), eq("lambda:InvokeFunction"), eq(FUNCTION), anyString(), eq(OWNER)))
                .thenReturn(policy);

        assertEquals(expectedStatus, invoke());
        verify(direct).authorize("apigateway", "lambda:InvokeFunction", FUNCTION,
                "arn:aws:execute-api:us-east-1:" + OWNER + ":api/prod/POST/", OWNER);
        if (policy == Decision.DENY) {
            verifyNoInteractions(lambda);
        } else {
            verify(lambda).invokeTarget(eq("us-east-1"), eq(FUNCTION), any(byte[].class), any());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"MALFORMED", "UNKNOWN_KEY", "INVALID_TOKEN", "EXPIRED", "MISMATCH"})
    void anInvalidSignatureCannotFallBackToTheBackendServicePolicy(String failure) {
        signatureFails(ExecuteApiSigV4Authorizer.Failure.valueOf(failure));
        when(direct.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Decision.ALLOW);

        assertEquals(500, invoke());
        verifyNoInteractions(lambda, direct);
    }

    @Test
    void cacheHitDoesNotInvokeButCacheMissRechecksCaller() {
        cacheResponses();
        assertEquals(200, invoke());
        when(iam.resolveCallerContext(eq(KEY), any())).thenReturn(CallerContext.of(List.of()));
        assertEquals(200, invoke());
        stage.setCacheClusterEnabled(false);
        assertEquals(500, invoke());
        verify(lambda).invokeTarget(eq("us-east-1"), eq(FUNCTION), any(byte[].class), any());
    }

    @ParameterizedTest
    @CsvSource({"false,none,false", "false,every call,true", "false,calls through a service,true",
            "false,direct calls,false", "true,none,false", "true,every call,true",
            "true,calls through a service,true", "true,direct calls,false"})
    void genericBackendCallerPoliciesAreCheckedForJsonAndQuery(boolean query, String deniedCalls, boolean denied) {
        String target = "arn:aws:sns:us-east-1:" + OWNER + ":backend";
        String publish = "\"Action\":\"sns:Publish\",\"Resource\":\"" + target + "\"";
        String deny = switch (deniedCalls) {
            case "every call" -> ",{\"Effect\":\"Deny\"," + publish + "}";
            case "calls through a service" -> ",{\"Effect\":\"Deny\"," + publish
                    + ",\"Condition\":{\"Bool\":{\"aws:ViaAWSService\":\"true\"}}}";
            case "direct calls" -> ",{\"Effect\":\"Deny\"," + publish
                    + ",\"Condition\":{\"Bool\":{\"aws:ViaAWSService\":\"false\"}}}";
            default -> "";
        };
        String callerPolicy = "{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"execute-api:Invoke\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Allow\"," + publish + "}" + deny + "]}";
        when(iam.resolveCallerContext(eq(KEY), any())).thenReturn(CallerContext.of(List.of(callerPolicy)));
        method.setAuthorizationType("AWS_IAM");
        integration.setType("AWS");
        integration.setUri("arn:aws:apigateway:us-east-1:sns:" + (query ? "path//" : "action/Publish"));
        String request = query ? "Action=Publish&TopicArn=" + target + "&Message=hello"
                : "{\"TopicArn\":\"" + target + "\",\"Message\":\"hello\"}";
        integration.setRequestTemplates(Map.of("application/json", request));
        doReturn(Optional.empty()).when(integrations).serviceCallRefusal(any(), any(), any(), any(),
                any(), any(), any(), anyBoolean());
        doReturn(Optional.empty()).when(integrations).serviceFormCallRefusal(any(), any(), any(), any(),
                any(), any(), any(), anyBoolean());
        doAnswer(invocation -> {
            JsonNode body = invocation.<SentRequest>getArgument(2).body();
            RoleResourceAccessAuthorizer.CheckDecision decision = invocation.getArgument(5);
            for (RequestChecks.Check check : RequestChecks.of("sns:Publish", body, "aws", "us-east-1", OWNER, null,
                    new PassedRoleLookups(null, List.of()))) {
                Optional<String> refusal = decision.refusal(check, check.context());
                if (refusal.isPresent()) {
                    return refusal;
                }
            }
            return Optional.empty();
        }).when(integrations).serviceRequestRefusalAs(any(), any(), any(), any(), any(), any());
        doAnswer(invocation -> {
            MultivaluedMap<String, String> form = invocation.getArgument(2);
            RoleResourceAccessAuthorizer.CheckDecision decision = invocation.getArgument(5);
            for (RequestChecks.Check check : RequestChecks.ofForm("sns:Publish", form, "aws", "us-east-1", OWNER,
                    null, new PassedRoleLookups(null, List.of()), null)) {
                Optional<String> refusal = decision.refusal(check, check.context());
                if (refusal.isPresent()) {
                    return refusal;
                }
            }
            return Optional.empty();
        }).when(integrations).serviceFormRequestRefusalAs(any(), any(), any(), any(), any(), any());
        doReturn(Response.ok("ok").build()).when(router).invoke(any(), any(), any(), any(), any());
        doReturn(Response.ok("ok").build()).when(router).invokeQuery(any(), any(), any(), any());
        invoke();
        if (denied) {
            verify(router, never()).invoke(any(), any(), any(), any(), any());
            verify(router, never()).invokeQuery(any(), any(), any(), any());
        } else if (query) {
            verify(router).invokeQuery(eq("sns"), any(), eq("us-east-1"), any());
        } else {
            verify(router).invoke(eq("sns"), eq("Publish"), any(), eq("us-east-1"), any());
        }
    }

    // A test invocation is validated against its own request, which has no URL: a required query parameter the
    // path it simulates gives passes the validator, and one it lacks is named.
    @Test
    void aTestInvocationsRequiredParametersAreReadFromItsOwnRequest() throws Exception {
        integration.setType("MOCK");
        method.setRequestValidatorId("required");
        method.setRequestParameters(Map.of("method.request.querystring.wanted", true));
        when(gateway.getResource("us-east-1", "api", "root")).thenReturn(resource);
        when(gateway.getMethod("us-east-1", "api", "root", "POST")).thenReturn(method);
        when(gateway.getRequestValidator("us-east-1", "api", "required"))
                .thenReturn(new RequestValidator("required", "required", false, true));

        TestInvokeMethodResult lacking = controller().testInvokeMethod("us-east-1", "api", "root", "POST",
                mapper.readTree("{\"pathWithQueryString\":\"/?other=1\"}"));
        TestInvokeMethodResult given = controller().testInvokeMethod("us-east-1", "api", "root", "POST",
                mapper.readTree("{\"pathWithQueryString\":\"/?wanted=yes\"}"));

        assertEquals(400, lacking.status());
        assertTrue(lacking.body().contains("Missing required request parameters: [wanted]"), lacking.body());
        assertTrue(lacking.log().contains("Request validation failed"), lacking.log());
        assertFalse(given.log().contains("Request validation failed"), given.log());
    }
}
