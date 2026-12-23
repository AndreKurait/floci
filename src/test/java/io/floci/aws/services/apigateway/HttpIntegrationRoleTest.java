package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.proxy.HttpProxyInvoker;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.ServiceRoleLambdaContract;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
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

class HttpIntegrationRoleTest extends ServiceRoleLambdaContract {
    private Integration integration;
    private ApiGatewayExecuteController controller;
    private HttpHeaders headers;
    private UriInfo uri;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        ApiGatewayV2Service gateway = mock(ApiGatewayV2Service.class);
        integration = new Integration();
        integration.setIntegrationType("AWS_PROXY");
        integration.setIntegrationUri("backend:live");
        integration.setCredentialsArn(ROLE);
        integration.setPayloadFormatVersion("2.0");
        Route route = new Route();
        route.setRouteKey("GET /items");
        route.setAuthorizationType("NONE");
        route.setTarget("integrations/backend");
        when(gateway.getApi("us-east-1", "api")).thenReturn(new Api());
        when(gateway.findMatchingRoute("us-east-1", "api", "GET", "/items")).thenReturn(route);
        when(gateway.getIntegration("us-east-1", "api", "backend")).thenReturn(integration);
        headers = mock(HttpHeaders.class);
        when(headers.getRequestHeaders()).thenReturn(new MultivaluedHashMap<>());
        uri = mock(UriInfo.class);
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/api/prod/"));
        when(lambda.invokeTarget(anyString(), anyString(), any(byte[].class), any())).thenReturn(
                new InvokeResult(200, null, "{\"statusCode\":200,\"body\":\"ok\"}".getBytes(StandardCharsets.UTF_8), null, "request"));
        ApiGatewayExecuteRouteContext routeContext = new ApiGatewayExecuteRouteContext();
        routeContext.routeToHttpApi("us-east-1");
        controller = new ApiGatewayExecuteController(null, null, gateway, lambda,
                new RegionResolver("us-east-1", OWNER), mapper, null, null, null, null, null,
                routeContext, null, new RequestContext(), null, null, null, direct, roles, null, null,
                new HttpProxyInvoker(), Clock.systemUTC(), allowing(ApiGatewayIntegrationAuthorizer.class),
                mock(ExecuteApiResourcePolicy.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-role", "wrong-path", "foreign-role", "trust", "identity", "qualifier", "boundary", "scp", "resource", "partition", "source-condition"})
    void roleDenialStopsInvocation(String cause) {
        deny(cause);
        assertEquals(500, invoke());
        verifyNoInteractions(lambda, direct);
    }

    @ParameterizedTest
    @ValueSource(strings = {"*"})
    void callerCredentialsRetainSeparateUnqualifiedPath(String credentials) {
        integration.setCredentialsArn(credentials);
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

    @Override
    protected int invoke() {
        try (Response response = controller.handleGet(headers, uri, "api", "prod", "items")) {
            return response.getStatus();
        }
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
