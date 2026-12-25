package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamEnforcementFilter.CallerRefusal;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.ExecuteApiResourcePolicy;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.model.Stage;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ScpProvider;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.ServerWebSocket;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Method;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * A WebSocket API's {@code $connect} route under {@code AWS_IAM} is decided once, by
 * {@link ExecuteApiResourcePolicy#webSocketRouteRefusal}: the upgrade's verified credential, {@code execute-api:Invoke}
 * on the route's ARN in the format the generated table gives it (the same {@code api/stage/$connect} ARN this handler
 * checked before), and the upgrade's own address and TLS state, with no resource policy read. The upgrade must be
 * signed whether IAM enforcement is on or not. The legacy {@code test} key, which that check leaves unchecked, acts
 * as its account's root, whose service control policies still apply.
 */
class WebSocketRouteIamTest {
    private static final String OWNER = "111122223333";
    private static final String REGION = "us-east-1";
    private static final String USER = "arn:aws:iam::" + OWNER + ":user/caller";
    private static final String ROOT = "arn:aws:iam::" + OWNER + ":root";
    private static final String ROUTE_ARN = "arn:aws:execute-api:us-east-1:" + OWNER + ":api/prod/$connect";
    private static final String DENY_ALL = "{\"Statement\":{\"Effect\":\"Deny\",\"Action\":\"execute-api:Invoke\","
            + "\"Resource\":\"" + ROUTE_ARN + "\"}}";
    private static final String KEY = "caller-key";
    private static final String VERIFIED = "AWS4-HMAC-SHA256 Credential=" + KEY
            + "/20261221/us-east-1/execute-api/aws4_request";

    private final ApiGatewayV2Service apiService = mock(ApiGatewayV2Service.class);
    private final WebSocketConnectionManager connections = mock(WebSocketConnectionManager.class);
    private final ExecuteApiSigV4Authorizer sigV4 = mock(ExecuteApiSigV4Authorizer.class);
    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private final ScpProvider scps = mock(ScpProvider.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final RoutingContext context = mock(RoutingContext.class);
    private final HttpServerRequest request = mock(HttpServerRequest.class);
    private final HttpServerResponse response = mock(HttpServerResponse.class);
    private final Vertx vertx = mock(Vertx.class);
    private Route route;
    private WebSocketHandler handler;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        when(config.hostname()).thenReturn(Optional.of("localhost"));
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(enforcement.enforces()).thenAnswer(invocation -> config.services().iam().enforcementEnabled());
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(invocation -> List.<ResourcePolicyProvider>of().iterator());
        Instance<ScpProvider> scpInstance = mock(Instance.class);
        when(scpInstance.isResolvable()).thenReturn(true);
        when(scpInstance.get()).thenReturn(scps);
        CallerCallAuthorizer callers = new CallerCallAuthorizer(config, mock(IamService.class),
                new IamPolicyEvaluator(mapper), providers, scpInstance);
        when(vertx.executeBlocking(any(Callable.class))).thenAnswer(invocation -> {
            Promise<Object> result = Promise.promise();
            result.complete(invocation.<Callable<Object>>getArgument(0).call());
            return result.future();
        });
        handler = handler(new ExecuteApiResourcePolicy(enforcement, mock(ApiGatewayService.class), callers));
        Map<String, Object> routingData = new HashMap<>();
        when(context.put(anyString(), any())).thenAnswer(invocation -> {
            routingData.put(invocation.getArgument(0), invocation.getArgument(1));
            return context;
        });
        when(context.get(anyString())).thenAnswer(invocation -> routingData.get(invocation.getArgument(0)));
        when(context.request()).thenReturn(request);
        when(context.response()).thenReturn(response);
        when(response.setStatusCode(anyInt())).thenReturn(response);
        when(request.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(request.method()).thenReturn(HttpMethod.GET);
        when(request.path()).thenReturn("/prod");
        when(request.toWebSocket()).thenReturn(Promise.<ServerWebSocket>promise().future());
        Api api = new Api();
        api.setProtocolType("WEBSOCKET");
        when(apiService.getApi(REGION, "api")).thenReturn(api);
        when(apiService.getStage(REGION, "api", "prod")).thenReturn(new Stage());
        route = new Route();
        route.setRouteKey("$connect");
        route.setAuthorizationType("AWS_IAM");
        when(apiService.findRouteByKey(REGION, "api", "$connect")).thenReturn(route);
        signedBy(KEY, USER);
    }

    private WebSocketHandler handler(ExecuteApiResourcePolicy resourcePolicy) {
        return new WebSocketHandler(apiService, null, connections, mock(RouteSelectionEvaluator.class),
                mock(WebSocketProxyEventBuilder.class), mock(WebSocketIntegrationInvoker.class),
                mock(WebSocketAuthorizerService.class), new RegionResolver(REGION, OWNER), config,
                JacksonConfig.jsonMapper(), vertx, sigV4, resourcePolicy, Clock.systemUTC());
    }

    private void signedBy(String accessKey, String callerArn) {
        when(sigV4.authorize(eq(REGION), anyString(), any(ExecuteApiSigV4Authorizer.Request.class), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(null, null,
                        new ExecuteApiSigV4Authorizer.CallerIdentity(accessKey, OWNER, callerArn, "caller"),
                        accessKey + "/20261221/us-east-1/execute-api/aws4_request"));
    }

    private void refuse() {
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(anyString(), anyString(), anyString(), anyMap(),
                any(RequestConnection.class))).thenReturn(Optional.of(new CallerRefusal(USER,
                        "because no identity-based policy allows the execute-api:Invoke action", "refused")));
    }

    private void allow() {
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(anyString(), anyString(), anyString(), anyMap(),
                any(RequestConnection.class))).thenReturn(Optional.empty());
    }

    @Test
    void upstreamConstructorRefusesIamWithoutAnAuthorizer() {
        WebSocketHandler legacy = new WebSocketHandler(apiService, connections, mock(RouteSelectionEvaluator.class),
                mock(WebSocketProxyEventBuilder.class), mock(WebSocketIntegrationInvoker.class),
                mock(WebSocketAuthorizerService.class), new RegionResolver(REGION, OWNER), config,
                JacksonConfig.jsonMapper(), vertx);
        assertEquals(403, invoke(legacy));
        route.setAuthorizationType("NONE");
        assertEquals(200, invoke(legacy));
    }

    @Test
    void routePermissionDenialRejectsConnection() {
        refuse();
        assertEquals(403, invoke());
        verifyNoInteractions(connections);
    }

    @Test
    void theRouteIsDecidedOnceOnTheTablesRouteArnInTheApiOwnersAccountAndRegion() {
        allow();
        assertEquals(200, invoke());
        verify(enforcement, times(1)).signedCallerRefusalWithoutResourcePolicy(eq(VERIFIED), eq("execute-api:Invoke"),
                eq(ROUTE_ARN), eq(Map.of()), any(RequestConnection.class));
        verify(enforcement, never()).signedCallerRefusal(anyString(), anyString(), anyString(), anyMap());
    }

    @Test
    void exactGrantIsRecheckedAfterRevocation() {
        allow();
        assertEquals(200, invoke());
        refuse();
        assertEquals(403, invoke());
    }

    /** "When you use IAM authorization, you must sign requests with SigV4": with IAM enforcement off as well. */
    @Test
    void disabledIamStillRequiresAValidSignatureButNoPolicy() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        refuse();
        assertEquals(200, invoke());
        when(sigV4.authorize(eq(REGION), anyString(), any(ExecuteApiSigV4Authorizer.Request.class), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(ExecuteApiSigV4Authorizer.Failure.MISMATCH, "bad", null));
        assertEquals(403, invoke());
    }

    @Test
    void noneRouteRetainsExistingAuthorization() {
        route.setAuthorizationType("NONE");
        refuse();
        assertEquals(200, invoke());
        verify(enforcement, never()).signedCallerRefusalWithoutResourcePolicy(anyString(), anyString(), anyString(),
                anyMap(), any(RequestConnection.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void verifiedLocalRootStillHonorsScp(boolean deny) {
        signedBy("test", ROOT);
        if (deny) {
            when(scps.effectiveScpLevels(OWNER)).thenReturn(List.of(List.of(DENY_ALL)));
        }
        assertEquals(deny ? 403 : 200, invoke());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void secureAndIpv6ConnectionsUseActualTransportValues(boolean secure) {
        allow();
        when(request.remoteAddress()).thenReturn(SocketAddress.inetSocketAddress(51000, "2001:db8::1"));
        when(request.isSSL()).thenReturn(secure);
        assertEquals(200, invoke());
        ArgumentCaptor<RequestConnection> upgrade = ArgumentCaptor.forClass(RequestConnection.class);
        verify(enforcement).signedCallerRefusalWithoutResourcePolicy(eq(VERIFIED), eq("execute-api:Invoke"),
                eq(ROUTE_ARN), anyMap(), upgrade.capture());
        assertEquals("2001:db8::1", upgrade.getValue().sourceIp());
        assertEquals(secure, upgrade.getValue().secure());
    }

    private int invoke() {
        return invoke(handler);
    }

    /** Runs the upgrade: 200 when it registered the connection, else the status the handler refused it with. */
    private int invoke(WebSocketHandler target) {
        clearInvocations(connections, response);
        try {
            Method method = WebSocketHandler.class.getDeclaredMethod("processUpgrade", RoutingContext.class,
                    String.class, String.class, String.class, String.class);
            method.setAccessible(true);
            method.invoke(target, context, "api", "prod", REGION, null);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
        ArgumentCaptor<Integer> status = ArgumentCaptor.forClass(Integer.class);
        verify(response, atMost(1)).setStatusCode(status.capture());
        if (!status.getAllValues().isEmpty()) {
            return status.getValue();
        }
        verify(connections).register(anyString(), any(ConnectionInfo.class));
        return 200;
    }
}
