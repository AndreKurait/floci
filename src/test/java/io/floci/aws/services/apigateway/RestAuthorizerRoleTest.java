package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.apigateway.model.ApiGatewayResource;
import io.floci.aws.services.apigateway.model.Authorizer;
import io.floci.aws.services.apigateway.model.Integration;
import io.floci.aws.services.apigateway.model.MethodConfig;
import io.floci.aws.services.apigateway.model.RestApi;
import io.floci.aws.services.apigateway.model.Stage;
import io.floci.aws.services.apigatewayv2.proxy.HttpProxyInvoker;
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

import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RestAuthorizerRoleTest extends ServiceRoleLambdaContract {
    private Integration integration;
    private Authorizer authorizer;
    private RestLambdaAuthorizer cache;
    private Stage stage;
    private ApiGatewayExecuteController controller;
    private HttpHeaders headers;
    private UriInfo uri;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ObjectMapper mapper = new ObjectMapper();
        ApiGatewayService gateway = mock(ApiGatewayService.class);
        when(gateway.getRestApi("us-east-1", "api")).thenReturn(new RestApi());
        integration = new Integration();
        integration.setType("MOCK");
        integration.setRequestTemplates(Map.of("application/json", "{\"statusCode\":200}"));
        integration.setUri("backend:live");
        integration.setCredentials(ROLE);
        MethodConfig method = new MethodConfig();
        method.setAuthorizationType("CUSTOM");
        method.setAuthorizerId("auth");
        authorizer = new Authorizer();
        authorizer.setId("auth");
        authorizer.setType("TOKEN");
        authorizer.setAuthorizerUri("arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/"
                + FUNCTION + "/invocations");
        authorizer.setAuthorizerCredentials(ROLE);
        authorizer.setAuthorizerResultTtlInSeconds("0");
        authorizer.setIdentitySource("method.request.header.Authorization");
        when(gateway.getAuthorizer("us-east-1", "api", "auth")).thenReturn(authorizer);
        cache = new RestLambdaAuthorizer(mapper, new AuthorizerPolicyEvaluator(evaluator));
        method.setMethodIntegration(integration);
        ApiGatewayResource resource = new ApiGatewayResource();
        resource.setId("root");
        resource.setPath("/");
        resource.setResourceMethods(Map.of("POST", method));
        when(gateway.resolveRestApiRegion("us-east-1", "api")).thenReturn("us-east-1");
        stage = new Stage();
        when(gateway.getStage("us-east-1", "api", "prod")).thenReturn(stage);
        when(gateway.stageWithResponseCache("us-east-1", "api", "prod"))
                .thenReturn(new ApiGatewayService.StageWithResponseCache(stage, new ConcurrentHashMap<>()));
        when(gateway.getResources("us-east-1", "api")).thenReturn(List.of(resource));
        headers = mock(HttpHeaders.class);
        MultivaluedHashMap<String, String> requestHeaders = new MultivaluedHashMap<>();
        requestHeaders.putSingle("Authorization", "token");
        when(headers.getRequestHeaders()).thenReturn(requestHeaders);
        when(headers.getHeaderString("Authorization")).thenReturn("token");
        uri = mock(UriInfo.class);
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/api/prod/"));
        when(lambda.invokeTarget(anyString(), anyString(), any(byte[].class), any())).thenReturn(
                new InvokeResult(200, null, "{\"principalId\":\"caller\",\"policyDocument\":{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"execute-api:Invoke\",\"Resource\":\"*\"}]}}".getBytes(StandardCharsets.UTF_8), null, "request"));
        controller = new ApiGatewayExecuteController(gateway, null, null, lambda,
                new RegionResolver("us-east-1", OWNER), mapper, null, null, null, null, null,
                new ApiGatewayExecuteRouteContext(), null, new RequestContext(), null, cache,
                new AuthorizerPolicyEvaluator(evaluator), direct, roles,
                new CallerCallAuthorizer(config, iam, evaluator, providers, scpInstance), null,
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
    void cachedResponseDoesNotInvokeAgainButUncachedRequestRechecksRole() {
        authorizer.setAuthorizerResultTtlInSeconds("300");
        assertEquals(200, invoke());
        when(iam.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of()));
        assertEquals(200, invoke());
        cache.flush(new StageScope(OWNER, "us-east-1", "api", "prod"));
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
        authorizer.setAuthorizerCredentials(credentials);
    }

    @Override
    protected void retarget() {
        authorizer.setAuthorizerUri(authorizer.getAuthorizerUri().replace("backend", "other"));
    }
}
