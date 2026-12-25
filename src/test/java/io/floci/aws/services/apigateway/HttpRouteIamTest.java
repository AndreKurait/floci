package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamEnforcementFilter.CallerRefusal;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvokeResult;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.CALLS_REAL_METHODS;

/**
 * An HTTP API route under {@code AWS_IAM} is decided once, by {@link ExecuteApiResourcePolicy#routeRefusal}: the
 * verified caller's credential, {@code execute-api:Invoke} on the route's ARN in the API owner's account and Region
 * (the {@code $default} route named by its key), and the transport facts the entry point observed, with no resource
 * policy read. A refusal is a 403 before the backend. The legacy {@code test} key, which that check leaves unchecked,
 * acts as its account's root, whose service control policies still apply.
 */
class HttpRouteIamTest {

    private static final String OWNER = "111122223333";
    private static final String INVOKE = "arn:aws:execute-api:us-east-1:" + OWNER + ":api/prod/GET/items";
    private static final String DENY_ALL = "{\"Statement\":{\"Effect\":\"Deny\",\"Action\":\"execute-api:Invoke\","
            + "\"Resource\":\"" + INVOKE + "\"}}";
    private static final String USER = "arn:aws:iam::" + OWNER + ":user/caller";
    private static final String ROOT = "arn:aws:iam::" + OWNER + ":root";
    private static final String ROLE = "arn:aws:iam::" + OWNER + ":role/service-role/integration";
    private static final String KEY = "caller-key";
    private static final String VERIFIED = "AWS4-HMAC-SHA256 Credential=" + KEY
            + "/20261221/us-east-1/execute-api/aws4_request";
    private ExecuteApiSigV4Authorizer signature;
    private Route route;
    private LambdaService lambda;
    private EmulatorConfig config;
    private ScpProvider scps;
    private IamEnforcementFilter enforcement;
    private ServiceCallAuthorizer direct;
    private ApiGatewayExecuteController controller;
    private HttpHeaders headers;
    private UriInfo uri;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        IamService iam = mock(IamService.class);
        ResourcePolicyProvider provider = mock(ResourcePolicyProvider.class, CALLS_REAL_METHODS);
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(invocation -> List.of(provider).iterator());
        scps = mock(ScpProvider.class);
        Instance<ScpProvider> scpInstance = mock(Instance.class);
        when(scpInstance.isResolvable()).thenReturn(true);
        when(scpInstance.get()).thenReturn(scps);
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(mapper);
        ServiceRoleCallAuthorizer roles = mock(ServiceRoleCallAuthorizer.class);
        direct = mock(ServiceCallAuthorizer.class);
        ApiGatewayV2Service gateway = mock(ApiGatewayV2Service.class);
        lambda = mock(LambdaService.class);
        Integration integration = new Integration();
        integration.setIntegrationType("AWS_PROXY");
        integration.setIntegrationUri("backend:live");
        integration.setCredentialsArn(ROLE);
        integration.setPayloadFormatVersion("2.0");
        route = new Route();
        route.setRouteKey("GET /items");
        route.setAuthorizationType("AWS_IAM");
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
        signature = mock(ExecuteApiSigV4Authorizer.class);
        signedBy(KEY, USER);
        enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenAnswer(invocation -> config.services().iam().enforcementEnabled());
        CallerCallAuthorizer callers = new CallerCallAuthorizer(config, iam, evaluator, providers, scpInstance);
        ApiGatewayExecuteRouteContext routeContext = new ApiGatewayExecuteRouteContext();
        routeContext.routeToHttpApi("us-east-1");
        controller = new ApiGatewayExecuteController(null, null, gateway, lambda,
                new RegionResolver("us-east-1", OWNER), mapper, null, null, null, null, null,
                routeContext, null, new RequestContext(), signature, null, null, direct, roles, callers,
                null, null, Clock.systemUTC(), allowing(ApiGatewayIntegrationAuthorizer.class),
                new ExecuteApiResourcePolicy(enforcement, mock(ApiGatewayService.class), callers));
    }

    private void signedBy(String accessKey, String callerArn) {
        when(signature.authorize(eq("us-east-1"), anyString(), any(), any(), any(), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(null, null,
                        new ExecuteApiSigV4Authorizer.CallerIdentity(accessKey, OWNER, callerArn, "caller"),
                        accessKey + "/20261221/us-east-1/execute-api/aws4_request"));
    }

    private void refuse() {
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Optional.of(new CallerRefusal(USER,
                        "because no identity-based policy allows the execute-api:Invoke action", "refused")));
    }

    private void allow() {
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Optional.empty());
    }

    @Test
    void theDecisionsRefusalStopsBackend() {
        refuse();
        try (Response response = controller.handleGet(headers, uri, "api", "prod", "items")) {
            assertEquals(403, response.getStatus());
            assertEquals("{\"message\":\"Forbidden\"}", String.valueOf(response.getEntity()));
        }
        verifyNoInteractions(lambda, direct);
    }

    @Test
    void theRouteIsDecidedOnceInTheApiOwnersAccountAndRegionWithoutAResourcePolicy() {
        allow();
        assertEquals(200, invoke());
        verify(enforcement, times(1)).signedCallerRefusalWithoutResourcePolicy(eq(VERIFIED),
                eq("execute-api:Invoke"), eq(INVOKE), anyMap());
        verify(enforcement, never()).signedCallerRefusal(anyString(), anyString(), anyString(), anyMap());
    }

    @Test
    void exactGrantIsRecheckedAfterRevocation() {
        allow();
        assertEquals(200, invoke());
        refuse();
        assertEquals(403, invoke());
        verify(lambda).invokeTarget(anyString(), anyString(), any(byte[].class), any());
    }

    @Test
    void disabledIamStillRequiresValidSignatureButNoPolicy() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        refuse();
        assertEquals(200, invoke());
        when(signature.authorize(eq("us-east-1"), anyString(), any(), any(), any(), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(ExecuteApiSigV4Authorizer.Failure.MISMATCH, "bad", null));
        assertEquals(403, invoke());
    }

    @Test
    void noneRouteRetainsExistingAuthorization() {
        route.setAuthorizationType("NONE");
        refuse();
        assertEquals(200, invoke());
        verifyNoInteractions(signature);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void verifiedLocalRootStillHonorsScp(boolean deny) {
        signedBy("test", ROOT);
        if (deny) {
            when(scps.effectiveScpLevels(OWNER)).thenReturn(List.of(List.of(DENY_ALL)));
        }
        assertEquals(deny ? 403 : 200, invoke());
        verify(enforcement, never()).signedCallerRefusalWithoutResourcePolicy(anyString(), anyString(), anyString(),
                anyMap());
    }

    @Test
    void defaultRouteUsesDefaultResourceInsteadOfConcreteMethodPath() {
        allow();
        route.setRouteKey("$default");
        assertEquals(200, invoke());
        verify(enforcement).signedCallerRefusalWithoutResourcePolicy(eq(VERIFIED), eq("execute-api:Invoke"),
                eq("arn:aws:execute-api:us-east-1:" + OWNER + ":api/prod/$default"), anyMap());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @SuppressWarnings("unchecked")
    void transportConditionsReachTheDecision(boolean secure) {
        allow();
        when(uri.getRequestUri()).thenReturn(URI.create((secure ? "https" : "http")
                + "://localhost/execute-api/api/prod/"));
        assertEquals(200, invoke());
        ArgumentCaptor<Map<String, List<String>>> conditions = ArgumentCaptor.forClass(Map.class);
        verify(enforcement).signedCallerRefusalWithoutResourcePolicy(eq(VERIFIED), eq("execute-api:Invoke"),
                eq(INVOKE), conditions.capture());
        assertEquals(List.of("127.0.0.1"), conditions.getValue().get("aws:SourceIp"));
        assertEquals(List.of(Boolean.toString(secure)), conditions.getValue().get("aws:SecureTransport"));
    }

    private int invoke() {
        try (Response response = controller.handleGet(headers, uri, "api", "prod", "items")) {
            return response.getStatus();
        }
    }
}
