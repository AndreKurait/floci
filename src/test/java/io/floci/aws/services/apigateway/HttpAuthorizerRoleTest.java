package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Authorizer;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.proxy.HttpProxyInvoker;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.ServiceRoleLambdaContract;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;

import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HttpAuthorizerRoleTest extends ServiceRoleLambdaContract {
    private Integration integration;
    private Authorizer authorizer;
    private ApiGatewayExecuteController controller;
    private HttpHeaders headers;
    private UriInfo uri;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        when(direct.authorize("apigateway", "lambda:InvokeFunction",
                "arn:aws:lambda:us-east-1:" + OWNER + ":function:integration",
                "arn:aws:execute-api:us-east-1:" + OWNER + ":api/prod/GET/items", OWNER))
                .thenReturn(Decision.ALLOW);
        ApiGatewayV2Service gateway = mock(ApiGatewayV2Service.class);
        integration = new Integration();
        integration.setIntegrationType("AWS_PROXY");
        integration.setIntegrationUri("arn:aws:lambda:us-east-1:" + OWNER + ":function:integration");
        integration.setPayloadFormatVersion("2.0");
        authorizer = new Authorizer();
        authorizer.setAuthorizerType("REQUEST");
        authorizer.setAuthorizerUri(FUNCTION);
        authorizer.setAuthorizerCredentialsArn(ROLE);
        authorizer.setAuthorizerPayloadFormatVersion("2.0");
        authorizer.setIdentitySource(List.of("$request.header.Authorization"));
        Route route = new Route();
        route.setRouteKey("GET /items");
        route.setAuthorizationType("CUSTOM");
        route.setAuthorizerId("auth");
        route.setTarget("integrations/backend");
        when(gateway.getApi("us-east-1", "api")).thenReturn(new Api());
        when(gateway.findMatchingRoute("us-east-1", "api", "GET", "/items")).thenReturn(route);
        when(gateway.getAuthorizer("us-east-1", "api", "auth")).thenReturn(authorizer);
        when(gateway.getIntegration("us-east-1", "api", "backend")).thenReturn(integration);
        headers = mock(HttpHeaders.class);
        MultivaluedHashMap<String, String> requestHeaders = new MultivaluedHashMap<>();
        requestHeaders.putSingle("Authorization", "token");
        when(headers.getRequestHeaders()).thenReturn(requestHeaders);
        when(headers.getHeaderString("Authorization")).thenReturn("token");
        uri = mock(UriInfo.class);
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/api/prod/"));
        when(lambda.invokeTarget(anyString(), anyString(), any(byte[].class), any())).thenAnswer(call -> {
            String payload = FUNCTION.equals(call.getArgument(1))
                    ? "{\"principalId\":\"caller\",\"policyDocument\":{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"execute-api:Invoke\",\"Resource\":\"*\"}]}}"
                    : "{\"statusCode\":200,\"body\":\"ok\"}";
            return new InvokeResult(200, null, payload.getBytes(StandardCharsets.UTF_8), null, "request");
        });
        ApiGatewayExecuteRouteContext routeContext = new ApiGatewayExecuteRouteContext();
        routeContext.routeToHttpApi("us-east-1");
        controller = new ApiGatewayExecuteController(null, null, gateway, lambda,
                new RegionResolver("us-east-1", OWNER), mapper, null, null, null, null, null,
                routeContext, null, new RequestContext(), null, null,
                new AuthorizerPolicyEvaluator(evaluator), direct, roles, null, null,
                new HttpProxyInvoker(), Clock.systemUTC(), allowing(ApiGatewayIntegrationAuthorizer.class),
                mock(ExecuteApiResourcePolicy.class));

    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-role", "wrong-path", "foreign-role", "trust", "identity", "qualifier", "boundary", "scp", "resource", "partition", "caller-sentinel", "star"})
    void roleDenialStopsInvocation(String cause) {
        deny(cause);
        assertEquals(500, invoke());
        verifyNoInteractions(lambda, direct);
    }

    @Test
    @Override
    protected void roleGrantAndRevocationUseSameQualifiedTarget() {
        assertEquals(200, invoke());
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        assertEquals(500, invoke());
        verify(lambda).invokeTarget(eq("us-east-1"), eq(FUNCTION), any(byte[].class), eq(InvocationType.RequestResponse));
        verify(direct).authorize("apigateway", "lambda:InvokeFunction",
                "arn:aws:lambda:us-east-1:" + OWNER + ":function:integration",
                "arn:aws:execute-api:us-east-1:" + OWNER + ":api/prod/GET/items", OWNER);
        verifyNoMoreInteractions(direct);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.0", "2.0"})
    void payloadFormatsPreserveRoleChecks(String version) {
        authorizer.setAuthorizerPayloadFormatVersion(version);
        assertEquals(200, invoke());
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        assertEquals(500, invoke());
    }

    @Test
    void missingIdentityPrecedesRoleResolution() {
        when(headers.getRequestHeaders()).thenReturn(new MultivaluedHashMap<>());
        when(headers.getHeaderString("Authorization")).thenReturn(null);
        assertEquals(401, invoke());
        verifyNoInteractions(iam, lambda);
    }

    @Override
    protected int invoke() {
        try (Response response = controller.handleGet(headers, uri, "api", "prod", "items")) {
            return response.getStatus();
        }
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
