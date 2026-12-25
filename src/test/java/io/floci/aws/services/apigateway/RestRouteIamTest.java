package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamEnforcementFilter.CallerRefusal;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.apigateway.model.ApiGatewayResource;
import io.floci.aws.services.apigateway.model.Integration;
import io.floci.aws.services.apigateway.model.MethodConfig;
import io.floci.aws.services.apigateway.model.RestApi;
import io.floci.aws.services.apigateway.model.Stage;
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
import java.util.concurrent.ConcurrentHashMap;

import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.CALLS_REAL_METHODS;

/**
 * A REST API method under {@code AWS_IAM} is decided once, by {@link ExecuteApiResourcePolicy}: the verified caller's
 * credential, {@code execute-api:Invoke} on the method's ARN, and the transport facts the entry point observed. A
 * refusal stops the call before the backend. The legacy {@code test} key, which that check leaves unchecked, acts as its
 * account's root, so an explicit deny in the API's resource policy still refuses it.
 */
class RestRouteIamTest {

    private static final String OWNER = "111122223333";
    private static final String INVOKE = "arn:aws:execute-api:us-east-1:" + OWNER + ":api/prod/POST/";
    private static final String USER = "arn:aws:iam::" + OWNER + ":user/caller";
    private static final String ROOT = "arn:aws:iam::" + OWNER + ":root";
    private static final String ROLE = "arn:aws:iam::" + OWNER + ":role/service-role/integration";
    private static final String KEY = "caller-key";
    private static final String CREDENTIAL = KEY + "/20261221/us-east-1/execute-api/aws4_request";
    private static final String VERIFIED = "AWS4-HMAC-SHA256 Credential=" + CREDENTIAL;
    private ExecuteApiSigV4Authorizer signature;
    private MethodConfig method;
    private LambdaService lambda;
    private EmulatorConfig config;
    private IamEnforcementFilter enforcement;
    private ResourcePolicyProvider provider;
    private ScpProvider scps;
    private ServiceCallAuthorizer direct;
    private ApiGatewayExecuteController controller;
    private HttpHeaders headers;
    private UriInfo uri;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ObjectMapper mapper = new ObjectMapper();
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        IamService iam = mock(IamService.class);
        provider = mock(ResourcePolicyProvider.class, CALLS_REAL_METHODS);
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(invocation -> List.of(provider).iterator());
        scps = mock(ScpProvider.class);
        Instance<ScpProvider> scpInstance = mock(Instance.class);
        when(scpInstance.isResolvable()).thenReturn(true);
        when(scpInstance.get()).thenReturn(scps);
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(mapper);
        ServiceRoleCallAuthorizer roles = mock(ServiceRoleCallAuthorizer.class);
        direct = mock(ServiceCallAuthorizer.class);
        ApiGatewayService gateway = mock(ApiGatewayService.class);
        Integration integration = new Integration();
        integration.setType("AWS_PROXY");
        integration.setUri("backend:live");
        integration.setCredentials(ROLE);
        method = new MethodConfig();
        method.setAuthorizationType("AWS_IAM");
        method.setMethodIntegration(integration);
        ApiGatewayResource resource = new ApiGatewayResource();
        resource.setId("root");
        resource.setPath("/");
        resource.setResourceMethods(Map.of("POST", method));
        when(gateway.resolveRestApiRegion("us-east-1", "api")).thenReturn("us-east-1");
        when(gateway.getRestApi("us-east-1", "api")).thenReturn(new RestApi());
        Stage stage = new Stage();
        when(gateway.getStage("us-east-1", "api", "prod")).thenReturn(stage);
        when(gateway.stageWithResponseCache("us-east-1", "api", "prod"))
                .thenReturn(new ApiGatewayService.StageWithResponseCache(stage, new ConcurrentHashMap<>()));
        when(gateway.getResources("us-east-1", "api")).thenReturn(List.of(resource));
        headers = mock(HttpHeaders.class);
        when(headers.getRequestHeaders()).thenReturn(new MultivaluedHashMap<>());
        uri = mock(UriInfo.class);
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/api/prod/"));
        lambda = mock(LambdaService.class);
        when(lambda.invokeTarget(anyString(), anyString(), any(byte[].class), any())).thenReturn(
                new InvokeResult(200, null, "{\"statusCode\":200,\"body\":\"ok\"}".getBytes(StandardCharsets.UTF_8), null, "request"));
        signature = mock(ExecuteApiSigV4Authorizer.class);
        signedBy(KEY, USER);
        enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenAnswer(invocation -> config.services().iam().enforcementEnabled());
        CallerCallAuthorizer callers = new CallerCallAuthorizer(config, iam, evaluator, providers, scpInstance);
        controller = new ApiGatewayExecuteController(gateway, null, null, lambda,
                new RegionResolver("us-east-1", OWNER), mapper, null, null, null, null, null,
                new ApiGatewayExecuteRouteContext(), null, new RequestContext(), signature, null, null, direct, roles,
                callers, null, null, Clock.systemUTC(), allowing(ApiGatewayIntegrationAuthorizer.class),
                new ExecuteApiResourcePolicy(enforcement, gateway, callers));
    }

    private void signedBy(String accessKey, String callerArn) {
        when(signature.authorize(eq("us-east-1"), anyString(), any(), any(), any(), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(null, null,
                        new ExecuteApiSigV4Authorizer.CallerIdentity(accessKey, OWNER, callerArn, "caller"),
                        accessKey + "/20261221/us-east-1/execute-api/aws4_request"));
    }

    private void refuse(String reason) {
        when(enforcement.signedCallerRefusal(anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Optional.of(new CallerRefusal(USER, reason, "refused")));
    }

    private void allow() {
        when(enforcement.signedCallerRefusal(anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Optional.empty());
    }

    @Test
    void theDecisionsRefusalStopsBackend() {
        refuse("because no identity-based policy allows the execute-api:Invoke action");
        assertEquals(403, invoke());
        verifyNoInteractions(lambda, direct);
    }

    @Test
    void theCallerIsDecidedOnceOnTheMethodArnForInvokeWithItsVerifiedCredential() {
        allow();
        assertEquals(200, invoke());
        verify(enforcement, times(1)).signedCallerRefusal(eq(VERIFIED), eq("execute-api:Invoke"), eq(INVOKE), anyMap());
    }

    @Test
    void grantRevocationIsCheckedOnEveryRequest() {
        allow();
        assertEquals(200, invoke());
        refuse("because no identity-based policy allows the execute-api:Invoke action");
        assertEquals(403, invoke());
        verify(lambda).invokeTarget(anyString(), anyString(), any(byte[].class), any());
    }

    @Test
    void anExplicitDenyIsAnsweredAsApiGatewayWordsIt() {
        refuse("with an explicit deny in a resource-based policy");
        try (Response response = controller.handlePost(headers, uri, "api", "prod", "", new byte[0])) {
            assertEquals(403, response.getStatus());
            assertTrue(String.valueOf(response.getEntity()).contains("with an explicit deny in a resource-based policy"));
        }
        verifyNoInteractions(lambda, direct);
    }

    @Test
    void disabledIamKeepsSignatureRequirement() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        refuse("unused with enforcement off");
        assertEquals(200, invoke());
        when(signature.authorize(eq("us-east-1"), anyString(), any(), any(), any(), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(ExecuteApiSigV4Authorizer.Failure.MISMATCH, "bad", null));
        assertEquals(403, invoke());
    }

    @Test
    void noneRoutePreservesExistingBehavior() {
        method.setAuthorizationType("NONE");
        assertEquals(200, invoke());
        verifyNoInteractions(signature);
        verify(enforcement, never()).signedCallerRefusal(anyString(), anyString(), anyString(), anyMap());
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
        verify(enforcement).signedCallerRefusal(eq(VERIFIED), eq("execute-api:Invoke"), eq(INVOKE),
                conditions.capture());
        assertEquals(List.of("127.0.0.1"), conditions.getValue().get("aws:SourceIp"));
        assertEquals(List.of(Boolean.toString(secure)), conditions.getValue().get("aws:SecureTransport"));
    }

    /**
     * The legacy key, which the filter lets act unchecked, acts as its account's root, so the API's resource policy
     * still binds it: Floci refused it under an explicit deny before these checks came from the generated tables.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theLegacyKeyStillMeetsAnExplicitDenyInTheResourcePolicy(boolean deny) {
        signedBy("test", ROOT);
        String document = "{\"Statement\":{\"Effect\":\"" + (deny ? "Deny" : "Allow")
                + "\",\"Principal\":\"*\",\"Action\":\"execute-api:Invoke\",\"Resource\":\"" + INVOKE + "\"}}";
        when(provider.getResourcePolicies("execute-api", INVOKE))
                .thenReturn(List.of(new ResourcePolicyProvider.ResourcePolicy(document, OWNER)));
        try (Response response = controller.handlePost(headers, uri, "api", "prod", "", new byte[0])) {
            assertEquals(deny ? 403 : 200, response.getStatus());
            if (deny) {
                assertTrue(String.valueOf(response.getEntity()).contains("User: " + ROOT
                        + " is not authorized to perform: execute-api:Invoke"));
            }
        }
        if (deny) {
            verifyNoInteractions(lambda, direct);
        }
        verify(enforcement, never()).signedCallerRefusal(anyString(), anyString(), anyString(), anyMap());
    }

    /** As the API's resource policy, the account's service control policies still bind the legacy key. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theLegacyKeyStillMeetsAServiceControlPolicyDeny(boolean deny) {
        signedBy("test", ROOT);
        if (deny) {
            when(scps.effectiveScpLevels(OWNER)).thenReturn(List.of(List.of("{\"Statement\":{\"Effect\":\"Deny\","
                    + "\"Action\":\"execute-api:Invoke\",\"Resource\":\"" + INVOKE + "\"}}")));
        }
        assertEquals(deny ? 403 : 200, invoke());
    }

    private int invoke() {
        try (Response response = controller.handlePost(headers, uri, "api", "prod", "", new byte[0])) {
            return response.getStatus();
        }
    }
}
