package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.services.apigateway.ApiGatewayIntegrationAuthorizer;
import io.floci.aws.services.apigateway.AuthorizerPolicyEvaluator;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Authorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.ServiceRoleLambdaContract;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WebSocketAuthorizerRoleTest extends ServiceRoleLambdaContract {
    private Authorizer authorizer;
    private WebSocketAuthorizerService service;
    private Map<String, List<String>> headers;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        ApiGatewayV2Service gateway = mock(ApiGatewayV2Service.class);
        authorizer = new Authorizer();
        authorizer.setAuthorizerType("REQUEST");
        authorizer.setAuthorizerUri(FUNCTION);
        authorizer.setAuthorizerCredentialsArn(ROLE);
        authorizer.setAuthorizerPayloadFormatVersion("2.0");
        authorizer.setIdentitySource(List.of("$request.header.Authorization"));
        when(gateway.getAuthorizer("us-east-1", "api", "auth")).thenReturn(authorizer);
        headers = Map.of("Authorization", List.of("token"));
        when(lambda.invokeTarget(anyString(), anyString(), any(byte[].class), any())).thenAnswer(call -> {
            String payload = FUNCTION.equals(call.getArgument(1))
                    ? "{\"principalId\":\"caller\",\"policyDocument\":{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"execute-api:Invoke\",\"Resource\":\"*\"}]}}"
                    : "{\"statusCode\":200,\"body\":\"ok\"}";
            return new InvokeResult(200, null, payload.getBytes(StandardCharsets.UTF_8), null, "request");
        });
        RegionResolver regions = new RegionResolver("us-east-1", OWNER);
        WebSocketProxyEventBuilder builder = new WebSocketProxyEventBuilder(mapper, regions);
        service = new WebSocketAuthorizerService(gateway, lambda, builder, mapper,
                new AuthorizerPolicyEvaluator(evaluator), direct, regions, roles,
                allowing(ApiGatewayIntegrationAuthorizer.class));

    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-role", "wrong-path", "foreign-role", "trust", "identity", "qualifier", "boundary",
            "scp", "resource", "partition", "star"})
    void roleDenialStopsInvocation(String cause) {
        deny(cause);
        assertEquals(500, invoke());
        verifyNoInteractions(lambda, direct);
    }

    /** The passthrough value names no role an authorizer can call as, so the function's policy decides the call. */
    @Test
    void callerPassthroughWithoutAnIdentityIsDecidedByTheFunctionPolicy() {
        useCredentials("arn:aws:iam::*:user/*");
        when(direct.authorize(eq("apigateway"), eq("lambda:InvokeFunction"), eq(FUNCTION), anyString(), eq(OWNER)))
                .thenReturn(Decision.DENY, Decision.ALLOW);

        assertEquals(500, invoke());
        verifyNoInteractions(lambda, iam);
        assertEquals(200, invoke());
    }

    @Test
    void missingIdentityPrecedesRoleResolution() {
        headers = Map.of();
        assertEquals(401, invoke());
        verifyNoInteractions(iam, lambda);
    }

    @Override
    protected int invoke() {
        return service.invokeAndEvaluate(
                new ConnectionInfo("connection", "api", "prod", "us-east-1", 0, 0, "127.0.0.1", "agent"), "auth",
                headers, Map.of(), new RequestConnection("127.0.0.1", false, RequestConnection.headerKeys(headers)),
                Map.of()).statusCode();
    }

    @Override
    protected void useCredentials(String credentials) {
        authorizer.setAuthorizerCredentialsArn(credentials);
    }

    @Override
    protected void retarget() {
        authorizer.setAuthorizerUri(authorizer.getAuthorizerUri().replace("backend", "other"));
    }
}
