package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.apigateway.ApiGatewayIntegrationAuthorizer;
import io.floci.aws.services.apigateway.AwsServiceRouter;
import io.floci.aws.services.apigateway.VtlTemplateEngine;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.ServiceRoleLambdaContract;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WebSocketIntegrationRoleTest extends ServiceRoleLambdaContract {
    private Integration integration;
    private WebSocketIntegrationInvoker service;
    private String routeKey = "$connect";

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        integration = new Integration();
        integration.setIntegrationType("AWS_PROXY");
        integration.setIntegrationUri("backend:live");
        integration.setCredentialsArn(ROLE);
        integration.setPayloadFormatVersion("2.0");
        when(lambda.invokeTarget(anyString(), anyString(), any(byte[].class), any())).thenReturn(
                new InvokeResult(200, null, "{\"statusCode\":200,\"body\":\"ok\"}".getBytes(StandardCharsets.UTF_8), null, "request"));
        service = new WebSocketIntegrationInvoker(lambda, mock(AwsServiceRouter.class), mapper,
                mock(VtlTemplateEngine.class), direct, new RegionResolver("us-east-1", OWNER), roles,
                mock(CallerCallAuthorizer.class),
                InetAddress::getAllByName, allowing(ApiGatewayIntegrationAuthorizer.class));

    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-role", "wrong-path", "foreign-role", "trust", "identity", "qualifier", "boundary", "scp", "resource", "partition", "source-condition"})
    void roleDenialStopsInvocation(String cause) {
        deny(cause);
        assertEquals(500, invoke());
        verifyNoInteractions(lambda, direct);
    }

    /** Without an IAM identity to pass through, the function's policy decides the call. */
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
    void callerCredentialsRetainSeparateUnqualifiedPath() {
        integration.setCredentialsArn("*");
        assertEquals(200, invoke());
        verifyNoInteractions(iam, direct);
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS", "AWS_PROXY"})
    void bothExistingLambdaIntegrationTypesUseRoles(String type) {
        integration.setIntegrationType(type);
        assertEquals(200, invoke());
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        assertEquals(500, invoke());
    }

    @ParameterizedTest
    @ValueSource(strings = {"$connect", "$disconnect", "$default", "send"})
    void eachRouteChecksRoleBeforeInvocation(String route) {
        routeKey = route;
        assertEquals(200, invoke());
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        assertEquals(500, invoke());
        verify(lambda).invokeTarget(eq("us-east-1"), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse));
    }

    @Test
    void stageVariableTargetIsAuthorizedOnce() {
        integration.setIntegrationUri("backend:${stageVariables.alias}");
        assertEquals(200, invoke());
        verify(lambda).invokeTarget(eq("us-east-1"), eq(FUNCTION), any(byte[].class),
                eq(InvocationType.RequestResponse));
    }

    @AfterEach
    void close() {
        service.shutdown();
    }

    @Override
    protected int invoke() {
        return service.invoke("us-east-1", "api", "prod", routeKey, integration, "{}",
                Map.of("alias", "live"), Map.of(), Map.of()).statusCode();
    }

    @Override
    protected void useCredentials(String credentials) {
        integration.setCredentialsArn(credentials);
    }

    @Override
    protected void retarget() {
        integration.setIntegrationUri(integration.getIntegrationUri().replace("backend", "other"));
    }
}
