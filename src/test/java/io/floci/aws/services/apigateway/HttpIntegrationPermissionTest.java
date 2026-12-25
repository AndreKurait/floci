package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.proxy.HttpProxyInvoker;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;

import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HttpIntegrationPermissionTest {

    private final Integration integration = new Integration();
    private final EmulatorConfig.IamServiceConfig iam = mock(EmulatorConfig.IamServiceConfig.class);
    private String policy;
    private String routeKey = "GET /items";
    private ServiceCallAuthorizer serviceCallAuthorizer;
    private final ServiceRoleCallAuthorizer roles = mock(ServiceRoleCallAuthorizer.class);
    private ObjectMapper mapper;
    private ApiGatewayV2Service gateway;
    private LambdaService lambda;
    private HttpHeaders headers;
    private UriInfo uri;
    private CurrentVertxRequest currentVertxRequest;
    private SocketAddress remoteAddress;

    @BeforeEach
    void setUp() {
        mapper = JacksonConfig.jsonMapper();
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(config.services()).thenReturn(services);
        when(services.iam()).thenReturn(iam);
        when(iam.enforcementEnabled()).thenReturn(true);
        ResourcePolicyProvider provider = (scope, arn) -> {
            assertEquals("lambda", scope);
            assertEquals("arn:aws:lambda:us-west-2:444455556666:function:backend:live", arn);
            return policy == null ? List.of() : List.of(new ResourcePolicyProvider.ResourcePolicy(policy,
                    "444455556666"));
        };
        @SuppressWarnings("unchecked")
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(invocation -> List.of(provider).iterator());
        serviceCallAuthorizer = new ServiceCallAuthorizer(config, new IamPolicyEvaluator(mapper), providers);
        gateway = mock(ApiGatewayV2Service.class);
        lambda = mock(LambdaService.class);
        headers = mock(HttpHeaders.class);
        uri = mock(UriInfo.class);
        currentVertxRequest = mock(CurrentVertxRequest.class);
        RoutingContext routingContext = mock(RoutingContext.class);
        HttpServerRequest request = mock(HttpServerRequest.class);
        HttpConnection connection = mock(HttpConnection.class);
        remoteAddress = mock(SocketAddress.class);
        when(currentVertxRequest.getCurrent()).thenReturn(routingContext);
        when(routingContext.request()).thenReturn(request);
        when(request.connection()).thenReturn(connection);
        when(connection.remoteAddress()).thenReturn(remoteAddress);
        when(remoteAddress.hostAddress()).thenReturn("127.0.0.1");
        when(headers.getRequestHeaders()).thenReturn(new MultivaluedHashMap<>());
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        integration.setIntegrationType("AWS_PROXY");
        integration.setIntegrationUri("arn:aws:lambda:us-west-2:444455556666:function:backend:live");
        when(lambda.invokeTarget(eq("us-east-1"), anyString(), any(byte[].class),
                eq(InvocationType.RequestResponse))).thenReturn(result("{\"statusCode\":200,\"body\":\"allowed\"}"));

    }

    @ParameterizedTest
    @ValueSource(strings = {"1.0", "2.0"})
    void missingPermissionPreventsInvocation(String version) {
        assertEquals(500, invoke(version));
        verifyNoInteractions(lambda);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.0", "2.0"})
    void qualifiedForeignGrantThenRevocation(String version) {
        policy = grant();
        assertEquals(200, invoke(version));
        policy = null;
        assertEquals(500, invoke(version));
        verify(lambda, times(1)).invokeTarget(eq("us-east-1"),
                eq("arn:aws:lambda:us-west-2:444455556666:function:backend:live"),
                any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @ParameterizedTest
    @ValueSource(strings = {"principal", "account", "api", "stage", "method", "path", "region", "qualifier", "deny"})
    void mismatchedPermissionPreventsInvocation(String mismatch) {
        policy = switch (mismatch) {
            case "principal" -> grant().replace("apigateway.amazonaws.com", "sns.amazonaws.com");
            case "account" -> grant().replace("AWS:SourceAccount\":\"000000000000", "AWS:SourceAccount\":\"999900001111");
            case "api" -> grant().replace("api/test", "other/test");
            case "stage" -> grant().replace("api/test", "api/other");
            case "method" -> grant().replace("/GET/", "/POST/");
            case "path" -> grant().replace("/items", "/other");
            case "region" -> grant().replace("execute-api:us-west-2", "execute-api:us-east-1");
            case "qualifier" -> grant().replace("backend:live", "backend:other");
            case "deny" -> grant().replace("\"Effect\":\"Allow\"", "\"Effect\":\"Deny\"");
            default -> throw new AssertionError(mismatch);
        };
        assertEquals(500, invoke("2.0"));
        verifyNoInteractions(lambda);
    }

    @Test
    void disabledIamPreservesInvocation() {
        when(iam.enforcementEnabled()).thenReturn(false);
        assertEquals(200, invoke("2.0"));
    }

    @Test
    void configuredRoleRetainsItsSeparatePath() {
        integration.setCredentialsArn("arn:aws:iam::000000000000:role/authorizer");
        when(roles.authorizeWithoutSourceContext(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString())).thenReturn(IamPolicyEvaluator.Decision.DENY);
        assertEquals(500, invoke("2.0"));
        verifyNoInteractions(lambda);
    }

    @Test
    void literalStarIsDecidedAsARoleAndNotLetThrough() {
        integration.setCredentialsArn("*");
        when(roles.authorizeWithoutSourceContext(anyString(), eq("*"), anyString(), anyString(),
                anyString(), anyString())).thenReturn(IamPolicyEvaluator.Decision.DENY);
        assertEquals(500, invoke("2.0"));
        verify(roles).authorizeWithoutSourceContext(eq("apigateway"), eq("*"), eq("lambda:InvokeFunction"),
                anyString(), anyString(), anyString());
        verifyNoInteractions(lambda);
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS", "HTTP", "MOCK", "OTHER"})
    void anIntegrationOfAnotherTypeAlsoRequiresPermission(String type) {
        integration.setIntegrationType(type);
        assertEquals(500, invoke("2.0"));
        verifyNoInteractions(lambda);
        policy = grant();
        assertEquals(200, invoke("2.0"));
    }

    @Test
    void retargetDuringAuthorizationInvokesOnlyTheCheckedTarget() {
        policy = grant();
        ResourcePolicyProvider provider = (scope, arn) -> {
            integration.setIntegrationUri("arn:aws:lambda:us-west-2:444455556666:function:other:live");
            return List.of(new ResourcePolicyProvider.ResourcePolicy(policy, "444455556666"));
        };
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(config.services()).thenReturn(services);
        when(services.iam()).thenReturn(iam);
        @SuppressWarnings("unchecked")
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(invocation -> List.of(provider).iterator());
        serviceCallAuthorizer = new ServiceCallAuthorizer(config, new IamPolicyEvaluator(mapper), providers);
        assertEquals(200, invoke("2.0"));
        verify(lambda).invokeTarget(eq("us-east-1"),
                eq("arn:aws:lambda:us-west-2:444455556666:function:backend:live"),
                any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @Test
    void bareTargetUsesApiOwnerAndPreservesTheInvocationTarget() {
        integration.setIntegrationUri("backend:live");
        String arn = "arn:aws:lambda:us-east-1:000000000000:function:backend:live";
        ServiceCallAuthorizer authorizer = mock(ServiceCallAuthorizer.class);
        serviceCallAuthorizer = authorizer;
        assertEquals(200, invoke("2.0"));
        verify(authorizer).authorize("apigateway", "lambda:InvokeFunction", arn,
                "arn:aws:execute-api:us-east-1:000000000000:api/test/GET/items", "000000000000");
        verify(lambda).invokeTarget(eq("us-east-1"), eq(arn), any(byte[].class),
                eq(InvocationType.RequestResponse));
    }

    /** The grants name the route as API Gateway's guide, the AWS SAM and the AWS CDK write them. */
    @ParameterizedTest
    @CsvSource({
            "GET /items,      test,     items,    test/*/items",
            "GET /items/{id}, test,     items/42, */*/items/{id}",
            "GET /items/{id}, test,     items/42, */GET/items/*",
            "ANY /{proxy+},   test,     a/b,      */*/{proxy+}",
            "$default,        test,     a/b,      test/$default",
            "$default,        $default, a/b,      $default/$default",
            "$default,        $default, a/b,      */*",
    })
    void aGrantForTheRouteLetsApiGatewayInvoke(String route, String stage, String path, String granted) {
        routeKey = route;
        policy = grantFor(granted);
        assertEquals(200, invoke("2.0", stage, path));
    }

    @ParameterizedTest
    @CsvSource({
            "GET /items/{id}, items/42, */*/orders/{id}",
            "GET /items/{id}, items/42, */POST/items/{id}",
            "GET /items,      items,    */$default",
            "$default,        items,    */GET/items",
    })
    void aGrantForAnotherRouteDoesNotCoverThisOne(String route, String path, String granted) {
        routeKey = route;
        policy = grantFor(granted);
        assertEquals(500, invoke("2.0", "test", path));
        verifyNoInteractions(lambda);
    }

    private int invoke(String version) {
        return invoke(version, "test", "items");
    }

    private int invoke(String version, String stage, String path) {
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/api/" + stage + "/" + path));
        try (Response response = controller(version).handleGet(headers, uri, "api", stage, path)) {
            return response.getStatus();
        }
    }

    /** The grant for the API's {@code resource}, which may hold wildcards. */
    private String grantFor(String resource) {
        return grant().replace("api/test/GET/items", "api/" + resource).replace("StringEquals", "StringLike");
    }

    private String grant() {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"apigateway.amazonaws.com"},"Action":"lambda:InvokeFunction",
                "Resource":"arn:aws:lambda:us-west-2:444455556666:function:backend:live",
                "Condition":{"StringEquals":{"AWS:SourceArn":"arn:aws:execute-api:us-west-2:000000000000:api/test/GET/items",
                "AWS:SourceAccount":"000000000000"}}}]}
                """;
    }

    private ApiGatewayExecuteController controller(String version) {
        Route route = new Route();
        route.setRouteKey(routeKey);
        route.setAuthorizationType("NONE");
        route.setTarget("integrations/backend");
        integration.setPayloadFormatVersion(version);
        when(gateway.getApi("us-east-1", "api")).thenReturn(new Api());
        when(gateway.findMatchingRoute(eq("us-east-1"), eq("api"), eq("GET"), anyString())).thenReturn(route);
        when(gateway.getIntegration("us-east-1", "api", "backend")).thenReturn(integration);

        ApiGatewayExecuteRouteContext routeContext = new ApiGatewayExecuteRouteContext(currentVertxRequest);
        routeContext.routeToHttpApi("us-east-1");
        return new ApiGatewayExecuteController(null, null, gateway, lambda,
                new RegionResolver("us-east-1", "000000000000"), mapper, null, null, null, null, null,
                routeContext, null, null, null, null, new AuthorizerPolicyEvaluator(new IamPolicyEvaluator(mapper)),
                serviceCallAuthorizer, roles, null, null,
                new HttpProxyInvoker(), Clock.systemUTC(), allowing(ApiGatewayIntegrationAuthorizer.class),
                mock(ExecuteApiResourcePolicy.class));
    }

    private InvokeResult result(String payload) {
        return new InvokeResult(200, null, payload.getBytes(StandardCharsets.UTF_8), null, "request");
    }
}
