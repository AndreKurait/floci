package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.proxy.HttpProxyInvoker;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketConnectionManager;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvokeResult;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;

import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The execute controller over mocks: IAM enforcement on, each request signed by {@link #USER} with {@link #KEY}, and a
 * Lambda function that answers 200. {@link RestExecuteFixture} and {@link HttpExecuteFixture} put an API in front of
 * it. A test extends one of them, or holds one where it has a contract to extend, and changes the parts it is about
 * before its first request.
 */
abstract class ExecuteApiFixture {
    static final String REGION = "us-east-1";
    static final String OWNER = "111122223333";
    static final String ROLE = "arn:aws:iam::" + OWNER + ":role/service-role/integration";
    static final String FUNCTION = "arn:aws:lambda:us-east-1:" + OWNER + ":function:backend:live";
    static final String USER = "arn:aws:iam::" + OWNER + ":user/caller";
    static final String KEY = "caller-key";
    static final String ALLOWED_BY_AUTHORIZER = "{\"principalId\":\"caller\",\"policyDocument\":{\"Statement\":[{"
            + "\"Effect\":\"Allow\",\"Action\":\"execute-api:Invoke\",\"Resource\":\"*\"}]}}";

    ObjectMapper mapper = JacksonConfig.jsonMapper();
    final IamPolicyEvaluator evaluator = new IamPolicyEvaluator(mapper);
    final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    final IamService iam = mock(IamService.class);
    final ResourcePolicyProvider provider = mock(ResourcePolicyProvider.class, CALLS_REAL_METHODS);
    final ScpProvider scps = mock(ScpProvider.class);
    final ExecuteApiSigV4Authorizer signature = mock(ExecuteApiSigV4Authorizer.class);
    final CognitoUserPoolAuthorizer cognito = mock(CognitoUserPoolAuthorizer.class);
    final RestLambdaAuthorizer authorizers = new RestLambdaAuthorizer(mapper, new AuthorizerPolicyEvaluator(evaluator));
    final AwsServiceRouter router = mock(AwsServiceRouter.class, CALLS_REAL_METHODS);
    final WebSocketConnectionManager connections = mock(WebSocketConnectionManager.class);
    final HttpHeaders headers = mock(HttpHeaders.class);
    final MultivaluedMap<String, String> requestHeaders = new MultivaluedHashMap<>();
    final UriInfo uri = mock(UriInfo.class);
    String account = OWNER;
    CallerCallAuthorizer callers = new CallerCallAuthorizer(config, iam, evaluator, instance(provider), instance(scps));
    LambdaService lambda = mock(LambdaService.class);
    ServiceCallAuthorizer direct = mock(ServiceCallAuthorizer.class);
    ServiceRoleCallAuthorizer roles = mock(ServiceRoleCallAuthorizer.class);
    ApiGatewayIntegrationAuthorizer integrations = allowing(ApiGatewayIntegrationAuthorizer.class);
    ExecuteApiResourcePolicy policies = mock(ExecuteApiResourcePolicy.class);
    VtlTemplateEngine templates;
    Clock clock = Clock.systemUTC();
    ApiGatewayMetricsActivity metrics;

    ExecuteApiFixture() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(headers.getRequestHeaders()).thenReturn(requestHeaders);
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/api/prod/"));
        signedBy(KEY, USER);
        functionAnswers("{\"statusCode\":200,\"body\":\"ok\"}");
    }

    /** Sends one request to the API and returns its answer, for the caller to close. */
    abstract Response call();

    int invoke() {
        try (Response response = call()) {
            return response.getStatus();
        }
    }

    /** Takes the function and the authorizers of a contract the test extends. */
    void use(LambdaService function, ServiceCallAuthorizer serviceCalls, ServiceRoleCallAuthorizer roleCalls) {
        lambda = function;
        direct = serviceCalls;
        roles = roleCalls;
    }

    void signedBy(String accessKey, String callerArn) {
        when(signature.authorize(eq(REGION), anyString(), any(), any(), any(), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(null, null,
                        new ExecuteApiSigV4Authorizer.CallerIdentity(accessKey, OWNER, callerArn, "caller"),
                        accessKey + "/20261221/us-east-1/execute-api/aws4_request"));
    }

    void signatureFails(ExecuteApiSigV4Authorizer.Failure failure) {
        when(signature.authorize(eq(REGION), anyString(), any(), any(), any(), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(failure, "refused", null));
    }

    void functionAnswers(String payload) {
        when(lambda.invokeTarget(anyString(), anyString(), any(byte[].class), any())).thenReturn(result(payload));
    }

    static InvokeResult result(String payload) {
        return new InvokeResult(200, null, payload.getBytes(StandardCharsets.UTF_8), null, "request");
    }

    /** Sends the value an authorizer reads from the {@code Authorization} header, or none for null. */
    void sendToken(String token) {
        requestHeaders.remove("Authorization");
        if (token != null) {
            requestHeaders.putSingle("Authorization", token);
        }
        when(headers.getHeaderString("Authorization")).thenReturn(token);
    }

    ApiGatewayExecuteController controller(ApiGatewayService restApis, ApiGatewayV2Service httpApis,
                                           ApiGatewayExecuteRouteContext route) {
        RequestContext context = new RequestContext();
        context.setAccountId(account);
        return new ApiGatewayExecuteController(restApis, cognito, httpApis, lambda, new RegionResolver(REGION, account),
                mapper, templates, router, connections, null, null, route, null, context, signature,
                authorizers, new AuthorizerPolicyEvaluator(evaluator), direct, roles, callers, null,
                new HttpProxyInvoker(), clock, integrations, policies, null, metrics);
    }

    @SuppressWarnings("unchecked")
    static <T> Instance<T> instance(T bean) {
        Instance<T> beans = mock(Instance.class);
        when(beans.isResolvable()).thenReturn(true);
        when(beans.get()).thenReturn(bean);
        when(beans.iterator()).thenAnswer(call -> List.of(bean).iterator());
        return beans;
    }
}
