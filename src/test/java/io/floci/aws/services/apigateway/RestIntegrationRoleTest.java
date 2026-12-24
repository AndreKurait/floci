package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.apigateway.model.ApiGatewayResource;
import io.floci.aws.services.apigateway.model.Integration;
import io.floci.aws.services.apigateway.model.MethodConfig;
import io.floci.aws.services.apigateway.model.MethodSetting;
import io.floci.aws.services.apigateway.model.RestApi;
import io.floci.aws.services.apigateway.model.Stage;
import io.floci.aws.services.iam.IamPolicyEvaluator;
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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RestIntegrationRoleTest extends ServiceRoleLambdaContract {
    private Integration integration;
    private Stage stage;
    private ApiGatewayExecuteController controller;
    private ApiGatewayIntegrationAuthorizer integrationAuthorizer;
    private HttpHeaders headers;
    private UriInfo uri;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ObjectMapper mapper = new ObjectMapper();
        ApiGatewayService gateway = mock(ApiGatewayService.class);
        when(gateway.getRestApi("us-east-1", "api")).thenReturn(new RestApi());
        integration = new Integration();
        integration.setType("AWS_PROXY");
        integration.setUri("backend:live");
        integration.setCredentials(ROLE);
        MethodConfig method = new MethodConfig();
        method.setAuthorizationType("NONE");
        method.setMethodIntegration(integration);
        ApiGatewayResource resource = new ApiGatewayResource();
        resource.setId("root");
        resource.setPath("/");
        resource.setResourceMethods(Map.of("POST", method));
        when(gateway.resolveRestApiRegion("us-east-1", "api")).thenReturn("us-east-1");
        when(gateway.getRestApi("us-east-1", "api")).thenReturn(new RestApi());
        stage = new Stage();
        when(gateway.getStage("us-east-1", "api", "prod")).thenReturn(stage);
        when(gateway.stageWithResponseCache("us-east-1", "api", "prod"))
                .thenReturn(new ApiGatewayService.StageWithResponseCache(stage, new ConcurrentHashMap<>()));
        when(gateway.getResources("us-east-1", "api")).thenReturn(List.of(resource));
        headers = mock(HttpHeaders.class);
        when(headers.getRequestHeaders()).thenReturn(new MultivaluedHashMap<>());
        uri = mock(UriInfo.class);
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/api/prod/"));
        when(lambda.invokeTarget(anyString(), anyString(), any(byte[].class), any())).thenReturn(
                new InvokeResult(200, null, "{\"statusCode\":200,\"body\":\"ok\"}".getBytes(StandardCharsets.UTF_8), null, "request"));
        CallerCallAuthorizer callers = mock(CallerCallAuthorizer.class);
        when(callers.authorizeAnonymousResource(anyString(), anyString(), any(), anyBoolean()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        AwsServiceRouter serviceRouter = mock(AwsServiceRouter.class, CALLS_REAL_METHODS);
        integrationAuthorizer = mock(ApiGatewayIntegrationAuthorizer.class);
        when(integrationAuthorizer.mayCall(any(), any(), any(), any(), any(), any())).thenReturn(true);
        when(integrationAuthorizer.mayCallWithoutCallerIdentity(any(), any(), any(), any(), any(), any()))
                .thenReturn(true);
        controller = new ApiGatewayExecuteController(gateway, null, null, lambda,
                new RegionResolver("us-east-1", OWNER), mapper, null, serviceRouter, null, null, null,
                new ApiGatewayExecuteRouteContext(), null, new RequestContext(), null, null, null, direct, roles,
                callers, null, null, Clock.systemUTC(), integrationAuthorizer,
                mock(ExecuteApiResourcePolicy.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS", "AWS_PROXY"})
    void upstreamGateDenialStopsBothLambdaIntegrationModes(String type) {
        integration.setType(type);
        integration.setUri("arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/"
                + FUNCTION + "/invocations");
        when(integrationAuthorizer.mayCall(any(), any(), any(), any(), any(), any())).thenReturn(false);
        when(integrationAuthorizer.mayCallWithoutCallerIdentity(any(), any(), any(), any(), any(), any()))
                .thenReturn(false);

        assertEquals(500, invoke());
        verify(lambda, never()).invokeTarget(anyString(), anyString(), any(byte[].class), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-role", "wrong-path", "foreign-role", "trust", "identity", "qualifier", "boundary", "scp", "resource", "star"})
    void roleDenialStopsInvocation(String cause) {
        deny(cause);
        assertEquals(500, invoke());
        verifyNoInteractions(lambda, direct);
    }

    @Test
    void cachedResponseDoesNotInvokeAgainButUncachedRequestRechecksRole() {
        stage.setCacheClusterEnabled(true);
        MethodSetting setting = new MethodSetting();
        setting.setCachingEnabled(true);
        setting.setCacheTtlInSeconds(3600);
        stage.setMethodSettings(Map.of("*/*", setting));
        assertEquals(200, invoke());
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        assertEquals(200, invoke());
        stage.setCacheClusterEnabled(false);
        assertEquals(500, invoke());
        verify(lambda).invokeTarget(eq("us-east-1"), eq(FUNCTION), any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @Override
    protected int invoke() {
        try (Response response = controller.dispatch("POST", "api", "prod", "", headers, uri, new byte[0])) {
            return response.getStatus();
        }
    }

    @Override
    protected void useCredentials(String credentials) {
        integration.setCredentials(credentials);
    }

    @Override
    protected void retarget() {
        integration.setUri(integration.getUri().replace("backend", "other"));
    }
}
