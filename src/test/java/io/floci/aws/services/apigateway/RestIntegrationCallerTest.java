package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.apigateway.model.ApiGatewayResource;
import io.floci.aws.services.apigateway.model.Integration;
import io.floci.aws.services.apigateway.model.MethodConfig;
import io.floci.aws.services.apigateway.model.MethodSetting;
import io.floci.aws.services.apigateway.model.RequestValidator;
import io.floci.aws.services.apigateway.model.RestApi;
import io.floci.aws.services.apigateway.model.Stage;
import io.floci.aws.services.apigateway.model.TestInvokeMethodResult;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.CALLS_REAL_METHODS;

class RestIntegrationCallerTest {

    private static final String OWNER = "111122223333";
    private static final String ROLE = "arn:aws:iam::" + OWNER + ":role/service-role/integration";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:" + OWNER + ":function:backend:live";
    private static final String ALLOW = "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"lambda:InvokeFunction\",\"Resource\":\"" + FUNCTION + "\"}}";
    private static final String USER = "arn:aws:iam::" + OWNER + ":user/caller";
    private static final String KEY = "caller-key";
    private ExecuteApiSigV4Authorizer signature;
    private MethodConfig method;
    private Integration integration;
    private Stage stage;
    private LambdaService lambda;
    private IamService iam;
    private EmulatorConfig config;
    private ScpProvider scps;
    private ResourcePolicyProvider provider;
    private ServiceCallAuthorizer direct;
    private ApiGatewayExecuteController controller;
    private ApiGatewayService gateway;
    private ApiGatewayResource resource;
    private ApiGatewayIntegrationAuthorizer integrationAuthorizer;
    private ServiceRoleCallAuthorizer roles;
    private AwsServiceRouter serviceRouter;
    private HttpHeaders headers;
    private UriInfo uri;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ObjectMapper mapper = new ObjectMapper();
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(config.services().apigateway().vtlMaxLoops()).thenReturn(10_000);
        when(config.services().apigateway().vtlMaxOutputChars()).thenReturn(1_048_576);
        when(config.services().apigateway().vtlTimeoutMillis()).thenReturn(5_000L);
        iam = mock(IamService.class);
        provider = mock(ResourcePolicyProvider.class, CALLS_REAL_METHODS);
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(invocation -> List.of(provider).iterator());
        scps = mock(ScpProvider.class);
        Instance<ScpProvider> scpInstance = mock(Instance.class);
        when(scpInstance.isResolvable()).thenReturn(true);
        when(scpInstance.get()).thenReturn(scps);
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(mapper);
        roles = mock(ServiceRoleCallAuthorizer.class);
        direct = mock(ServiceCallAuthorizer.class);
        gateway = mock(ApiGatewayService.class);
        when(gateway.getRestApi("us-east-1", "api")).thenReturn(new RestApi());
        lambda = mock(LambdaService.class);
        integration = new Integration();
        integration.setType("AWS_PROXY");
        integration.setUri("backend:live");
        integration.setCredentials("arn:aws:iam::*:user/*");
        method = new MethodConfig();
        method.setAuthorizationType("NONE");
        method.setMethodIntegration(integration);
        resource = new ApiGatewayResource();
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
        when(headers.getRequestHeaders()).thenReturn(new MultivaluedHashMap<>());
        uri = mock(UriInfo.class);
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/api/prod/"));
        when(lambda.invokeTarget(anyString(), anyString(), any(byte[].class), any())).thenReturn(
                new InvokeResult(200, null, "{\"statusCode\":200,\"body\":\"ok\"}".getBytes(StandardCharsets.UTF_8), null, "request"));
        signature = mock(ExecuteApiSigV4Authorizer.class);
        when(signature.authorize(any(), anyString(), any(), any(), any(), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(null, null,
                        new ExecuteApiSigV4Authorizer.CallerIdentity(KEY, OWNER, USER, "caller")));
        when(iam.resolveAccountId(KEY)).thenReturn(Optional.of(OWNER));
        when(iam.resolveCallerContext(eq(KEY), any())).thenReturn(CallerContext.of(List.of(ALLOW)));
        when(iam.resolveCallerArns(KEY)).thenReturn(Optional.of(new IamService.CallerArns(USER, USER)));
        CallerCallAuthorizer callers = new CallerCallAuthorizer(config, iam, evaluator, providers, scpInstance);
        serviceRouter = mock(AwsServiceRouter.class, CALLS_REAL_METHODS);
        integrationAuthorizer = spy(new ApiGatewayIntegrationAuthorizer(config, direct, null, null));
        controller = new ApiGatewayExecuteController(gateway, null, null, lambda,
                new RegionResolver("us-east-1", OWNER), mapper, new VtlTemplateEngine(mapper, config), serviceRouter, null, null, null,
                new ApiGatewayExecuteRouteContext(), null, new RequestContext(), signature, null, null, direct, roles,
                callers, null, null, Clock.systemUTC(), integrationAuthorizer,
                mock(ExecuteApiResourcePolicy.class));
    }

    @ParameterizedTest
    @CsvSource({"AWS,false", "AWS,true", "AWS_PROXY,false", "AWS_PROXY,true"})
    void upstreamGateDenialStopsBothLambdaIntegrationModes(String type, boolean registeredSessions) {
        doReturn(registeredSessions).when(integrationAuthorizer).evaluatesRegisteredRoleSessions();
        integration.setType(type);
        integration.setUri("arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/"
                + FUNCTION + "/invocations");
        doReturn(false).when(integrationAuthorizer).mayCall(any(), any(), any(), any(), any(), any());
        doReturn(false).when(integrationAuthorizer).mayCallWithoutCallerIdentity(
                any(), any(), any(), any(), any(), any());

        assertEquals(500, invoke());
        verify(lambda, never()).invokeTarget(anyString(), anyString(), any(byte[].class), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS", "AWS_PROXY"})
    void foreignCallerSentinelCannotReuseAnExecutionRoleDecision(String type) {
        integration.setType(type);
        integration.setUri("arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/"
                + FUNCTION + "/invocations");
        String credentials = "arn:aws-cn:iam::*:user/*";
        integration.setCredentials(credentials);
        doReturn(true).when(integrationAuthorizer).evaluatesRegisteredRoleSessions();
        doReturn(true).when(integrationAuthorizer).mayCallWithoutCallerIdentity(
                any(), any(), any(), any(), any(), any());
        when(roles.authorizeWithoutSourceContext("apigateway", credentials, "lambda:InvokeFunction", FUNCTION,
                OWNER, "aws")).thenReturn(Decision.DENY);

        assertEquals(500, invoke());
        verify(roles).authorizeWithoutSourceContext("apigateway", credentials, "lambda:InvokeFunction", FUNCTION,
                OWNER, "aws");
        verify(lambda, never()).invokeTarget(anyString(), anyString(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"identity", "qualifier", "boundary", "session", "scp", "resource", "inactive",
            "expired", "removed", "changed-principal", "foreign-key", "unverified", "anonymous", "partition"})
    void callerDenialStopsInvocation(String cause) {
        switch (cause) {
            case "identity" -> when(iam.resolveCallerContext(eq(KEY), any())).thenReturn(CallerContext.of(List.of()));
            case "qualifier" -> when(iam.resolveCallerContext(eq(KEY), any()))
                    .thenReturn(CallerContext.of(List.of(ALLOW.replace(":live", ":other"))));
            case "boundary" -> when(iam.resolveCallerContext(eq(KEY), any()))
                    .thenReturn(new CallerContext(List.of(ALLOW), null, ALLOW.replace("Allow", "Deny")));
            case "session" -> when(iam.resolveCallerContext(eq(KEY), any()))
                    .thenReturn(new CallerContext(List.of(ALLOW), ALLOW.replace("Allow", "Deny"), null));
            case "scp" -> when(scps.effectiveScpLevels(OWNER)).thenReturn(List.of(List.of(ALLOW.replace("Allow", "Deny"))));
            case "resource" -> resourcePolicy(FUNCTION, "Deny", USER);
            case "inactive" -> when(iam.isInactiveAccessKey(KEY)).thenReturn(true);
            case "expired" -> when(iam.isExpiredSession(eq(KEY), any())).thenReturn(true);
            case "removed" -> when(iam.resolveAccountId(KEY)).thenReturn(Optional.empty());
            case "changed-principal" -> when(iam.resolveCallerArns(KEY))
                    .thenReturn(Optional.of(new IamService.CallerArns(ROLE, ROLE)));
            case "foreign-key" -> when(iam.resolveAccountId(KEY)).thenReturn(Optional.of("444455556666"));
            case "unverified", "anonymous" -> when(signature.authorize(any(), anyString(), any(), any(), any(), any()))
                    .thenReturn(new ExecuteApiSigV4Authorizer.Result(ExecuteApiSigV4Authorizer.Failure.MISMATCH, "bad", null));
            case "partition" -> integration.setUri(FUNCTION.replace("arn:aws:", "arn:aws-cn:"));
            default -> throw new AssertionError(cause);
        }
        assertEquals(500, invoke());
        verifyNoInteractions(lambda, direct);
    }

    @ParameterizedTest
    @CsvSource({"AWS,ALLOW,200", "AWS,DENY,500", "AWS_PROXY,ALLOW,200", "AWS_PROXY,DENY,500"})
    void unsignedNoneRouteUsesOnlyTheBackendServicePolicy(String type, Decision policy, int expectedStatus) {
        integration.setType(type);
        integration.setUri("arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/"
                + FUNCTION + "/invocations");
        when(signature.authorize(any(), anyString(), any(), any(), any(), any()))
                .thenReturn(new ExecuteApiSigV4Authorizer.Result(
                        ExecuteApiSigV4Authorizer.Failure.MISSING, "unsigned", null));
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
        when(signature.authorize(any(), anyString(), any(), any(), any(), any()))
                .thenReturn(new ExecuteApiSigV4Authorizer.Result(
                        ExecuteApiSigV4Authorizer.Failure.valueOf(failure), "invalid", null));
        when(direct.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Decision.ALLOW);

        assertEquals(500, invoke());
        verifyNoInteractions(lambda, direct);
    }

    // Catches: a passed-through caller's call read as one the caller sent. API Gateway makes it for the caller, so a Deny
    // on calls through a service refuses it and a Deny on direct calls does not.
    @ParameterizedTest
    @CsvSource({"true,500", "false,200"})
    void aPassedThroughCallersCallIsOneMadeThroughAService(String viaService, int status) {
        String deny = "{\"Statement\":{\"Effect\":\"Deny\",\"Action\":\"lambda:InvokeFunction\",\"Resource\":\"*\","
                + "\"Condition\":{\"Bool\":{\"aws:ViaAWSService\":\"" + viaService + "\"}}}}";
        when(iam.resolveCallerContext(eq(KEY), any())).thenReturn(CallerContext.of(List.of(ALLOW, deny)));

        assertEquals(status, invoke());
    }

    @Test
    void verifiedIamRouteIdentityIsReusedWithoutSecondVerification() {
        method.setAuthorizationType("AWS_IAM");
        when(iam.resolveCallerContext(eq(KEY), any())).thenReturn(CallerContext.of(List.of(ALLOW,
                "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"execute-api:Invoke\",\"Resource\":\"*\"}}")));
        assertEquals(200, invoke());
        verify(signature).authorize(any(), anyString(), any(), any(), any(), any());
        verify(lambda).invokeTarget(eq("us-east-1"), eq(FUNCTION), any(byte[].class), any());
    }

    @Test
    void grantAndRevocationRecheckSameQualifiedTarget() {
        assertEquals(200, invoke());
        when(iam.resolveCallerContext(eq(KEY), any())).thenReturn(CallerContext.of(List.of()));
        assertEquals(500, invoke());
        verify(lambda).invokeTarget(eq("us-east-1"), eq(FUNCTION), any(byte[].class), any());
    }

    @Test
    void retargetDuringPolicyResolutionCannotChangeInvokedTarget() {
        when(iam.resolveCallerContext(eq(KEY), any())).thenAnswer(call -> {
            integration.setUri("other:live");
            return CallerContext.of(List.of(ALLOW));
        });
        assertEquals(200, invoke());
        verify(lambda).invokeTarget(eq("us-east-1"), eq(FUNCTION), any(byte[].class), any());
    }

    @Test
    void foreignTargetRequiresIdentityAndResourceGrant() {
        String foreign = FUNCTION.replace(OWNER, "444455556666");
        integration.setUri(foreign);
        when(iam.resolveCallerContext(eq(KEY), any())).thenReturn(CallerContext.of(List.of(ALLOW.replace(FUNCTION, foreign))));
        assertEquals(500, invoke());
        resourcePolicy(foreign, "Allow", USER);
        assertEquals(200, invoke());
        when(iam.resolveCallerContext(eq(KEY), any())).thenReturn(CallerContext.of(List.of()));
        assertEquals(500, invoke());
        verify(lambda).invokeTarget(eq("us-east-1"), eq(foreign), any(byte[].class), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void actualSessionArnAndFullRolePathArePreserved(boolean attached) {
        String session = "arn:aws:sts::" + OWNER + ":assumed-role/integration/issued-session";
        when(signature.authorize(any(), anyString(), any(), any(), any(), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(null, null,
                        new ExecuteApiSigV4Authorizer.CallerIdentity(KEY, OWNER, session, "session")));
        when(iam.resolveCallerArns(KEY)).thenReturn(Optional.of(new IamService.CallerArns(
                session, ROLE, IamService.CallerArns.TYPE_ASSUMED_ROLE, "role:issued-session", null, attached)));
        when(iam.resolveCallerContext(eq(KEY), any()))
                .thenReturn(new CallerContext(List.of(ALLOW), null, attached ? ALLOW : null));
        String deny = """
                {"Statement":{"Effect":"Deny","NotPrincipal":{"AWS":["arn:aws:iam::%s:root","%s"]},
                "Action":"lambda:InvokeFunction","Resource":"%s"}}""".formatted(OWNER, ROLE, FUNCTION);
        when(provider.getResourcePolicies("lambda", FUNCTION)).thenReturn(List.of(
                new ResourcePolicyProvider.ResourcePolicy(deny, OWNER)));
        assertEquals(attached ? 500 : 200, invoke());
    }

    @Test
    void resourceGrantUsesIssuedSessionArnWithoutSynthesizingAnother() {
        String session = "arn:aws:sts::" + OWNER + ":assumed-role/integration/issued-session";
        when(signature.authorize(any(), anyString(), any(), any(), any(), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(null, null,
                        new ExecuteApiSigV4Authorizer.CallerIdentity(KEY, OWNER, session, "session")));
        when(iam.resolveCallerArns(KEY)).thenReturn(Optional.of(new IamService.CallerArns(session, ROLE)));
        when(iam.resolveCallerContext(eq(KEY), any())).thenReturn(CallerContext.of(List.of()));
        resourcePolicy(FUNCTION, "Allow", session.replace("issued-session", "other-session"));
        assertEquals(500, invoke());
        resourcePolicy(FUNCTION, "Allow", session);
        assertEquals(200, invoke());
        verify(lambda).invokeTarget(eq("us-east-1"), eq(FUNCTION), any(byte[].class), any());
    }

    @Test
    void localRootStillObeysCurrentResourceAndScpDenials() {
        String root = "arn:aws:iam::" + OWNER + ":root";
        when(signature.authorize(any(), anyString(), any(), any(), any(), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(null, null,
                        new ExecuteApiSigV4Authorizer.CallerIdentity("test", OWNER, root, "root")));
        assertEquals(200, invoke());
        resourcePolicy(FUNCTION, "Deny", root);
        assertEquals(500, invoke());
        when(provider.getResourcePolicies("lambda", FUNCTION)).thenReturn(List.of());
        when(scps.effectiveScpLevels(OWNER)).thenReturn(List.of(List.of(ALLOW.replace("Allow", "Deny"))));
        assertEquals(500, invoke());
        when(scps.effectiveScpLevels(OWNER)).thenReturn(null);
        assertEquals(200, invoke());
        verify(lambda, times(2)).invokeTarget(eq("us-east-1"), eq(FUNCTION), any(byte[].class), any());
    }

    @Test
    void disabledIamPreservesUnsignedCallerMode() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        when(signature.authorize(any(), anyString(), any(), any(), any(), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(ExecuteApiSigV4Authorizer.Failure.MISSING, "missing", null));
        assertEquals(200, invoke());
        verify(iam, never()).resolveAccountId(anyString());
    }

    @Test
    void literalStarIsAnUnnamedRoleAndNotTheCallerPassthrough() {
        integration.setCredentials("*");
        doReturn(true).when(integrationAuthorizer).mayCallWithoutCallerIdentity(
                any(), any(), any(), any(), any(), any());
        when(roles.authorizeWithoutSourceContext("apigateway", "*", "lambda:InvokeFunction", FUNCTION,
                OWNER, "aws")).thenReturn(Decision.DENY);
        assertEquals(500, invoke());
        verify(lambda, never()).invokeTarget(anyString(), anyString(), any(byte[].class), any());
        verifyNoInteractions(signature);
    }

    @Test
    void cacheHitDoesNotInvokeButCacheMissRechecksCaller() {
        stage.setCacheClusterEnabled(true);
        MethodSetting setting = new MethodSetting();
        setting.setCachingEnabled(true);
        setting.setCacheTtlInSeconds(3600);
        stage.setMethodSettings(Map.of("*/*", setting));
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
        doReturn(Optional.empty()).when(integrationAuthorizer).serviceCallRefusal(any(), any(), any(), any(),
                any(), any(), any(), anyBoolean());
        doReturn(Optional.empty()).when(integrationAuthorizer).serviceFormCallRefusal(any(), any(), any(), any(),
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
        }).when(integrationAuthorizer).serviceRequestRefusalAs(any(), any(), any(), any(), any(), any());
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
        }).when(integrationAuthorizer).serviceFormRequestRefusalAs(any(), any(), any(), any(), any(), any());
        doReturn(Response.ok("ok").build()).when(serviceRouter).invoke(any(), any(), any(), any(), any());
        doReturn(Response.ok("ok").build()).when(serviceRouter).invokeQuery(any(), any(), any(), any());
        invoke();
        if (denied) {
            verify(serviceRouter, never()).invoke(any(), any(), any(), any(), any());
            verify(serviceRouter, never()).invokeQuery(any(), any(), any(), any());
        } else if (query) {
            verify(serviceRouter).invokeQuery(eq("sns"), any(), eq("us-east-1"), any());
        } else {
            verify(serviceRouter).invoke(eq("sns"), eq("Publish"), any(), eq("us-east-1"), any());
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
        ObjectMapper mapper = new ObjectMapper();

        TestInvokeMethodResult lacking = controller.testInvokeMethod("us-east-1", "api", "root", "POST",
                mapper.readTree("{\"pathWithQueryString\":\"/?other=1\"}"));
        TestInvokeMethodResult given = controller.testInvokeMethod("us-east-1", "api", "root", "POST",
                mapper.readTree("{\"pathWithQueryString\":\"/?wanted=yes\"}"));

        assertEquals(400, lacking.status());
        assertTrue(lacking.body().contains("Missing required request parameters: [wanted]"), lacking.body());
        assertTrue(lacking.log().contains("Request validation failed"), lacking.log());
        assertFalse(given.log().contains("Request validation failed"), given.log());
    }

    private void resourcePolicy(String target, String effect, String principal) {
        String policy = """
                {"Statement":{"Effect":"%s","Principal":{"AWS":"%s"},
                "Action":"lambda:InvokeFunction","Resource":"%s"}}""".formatted(effect, principal, target);
        when(provider.getResourcePolicies("lambda", target)).thenReturn(List.of(
                new ResourcePolicyProvider.ResourcePolicy(policy, target.contains("444455556666") ? "444455556666" : OWNER)));
    }

    private int invoke() {
        try (Response response = controller.dispatch("POST", "api", "prod", "", headers, uri, new byte[0])) {
            return response.getStatus();
        }
    }
}
