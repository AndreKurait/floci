package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.services.apigateway.ExecuteApiResourcePolicy;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer.CallerIdentity;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer.Failure;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer.Result;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.model.Stage;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.ServerWebSocket;
import io.vertx.ext.web.RoutingContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Method;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * What an upgrade puts on its connection's record, the one every later event of the connection is given: the caller
 * an IAM-authorized {@code $connect} verified and whether the connection needs one, and what a Lambda authorizer
 * returned. The {@code $connect} check reads the upgrade's own connection, its TLS state among it.
 */
class WebSocketUpgradeRecordTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final CallerIdentity CALLER = new CallerIdentity("AKIAEXAMPLE", ACCOUNT,
            "arn:aws:iam::" + ACCOUNT + ":user/caller", "AIDAEXAMPLE");
    private static final String CREDENTIAL = "AKIAEXAMPLE/20261221/" + REGION + "/execute-api/aws4_request";

    private final ApiGatewayV2Service apiService = mock(ApiGatewayV2Service.class);
    private final WebSocketConnectionManager connections = mock(WebSocketConnectionManager.class);
    private final WebSocketIntegrationInvoker invoker = mock(WebSocketIntegrationInvoker.class);
    private final WebSocketAuthorizerService authorizer = mock(WebSocketAuthorizerService.class);
    private final ExecuteApiSigV4Authorizer sigV4 = mock(ExecuteApiSigV4Authorizer.class);
    private final ExecuteApiResourcePolicy resourcePolicy = mock(ExecuteApiResourcePolicy.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final RoutingContext context = mock(RoutingContext.class);
    private final HttpServerRequest request = mock(HttpServerRequest.class);
    private final HttpServerResponse response = mock(HttpServerResponse.class);
    private final Integration integration = new Integration();
    private WebSocketHandler handler;

    @BeforeEach
    void setUp() {
        when(config.hostname()).thenReturn(Optional.of("localhost"));
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        RegionResolver regions = mock(RegionResolver.class);
        when(regions.getAccountId()).thenReturn(ACCOUNT);
        when(regions.getPartition()).thenReturn("aws");
        when(regions.partitionForRegion(REGION)).thenReturn("aws");
        Vertx vertx = mock(Vertx.class);
        when(vertx.executeBlocking(any(Callable.class))).thenAnswer(invocation -> {
            Promise<Object> result = Promise.promise();
            result.complete(invocation.<Callable<Object>>getArgument(0).call());
            return result.future();
        });
        handler = new WebSocketHandler(apiService, connections, mock(RouteSelectionEvaluator.class),
                mock(WebSocketProxyEventBuilder.class), invoker, authorizer, regions, config,
                JacksonConfig.jsonMapper(), vertx, sigV4, resourcePolicy, Clock.systemUTC());
        Map<String, Object> routingData = new HashMap<>();
        when(context.put(anyString(), any())).thenAnswer(invocation -> {
            routingData.put(invocation.getArgument(0), invocation.getArgument(1));
            return context;
        });
        when(context.get(anyString())).thenAnswer(invocation -> routingData.get(invocation.getArgument(0)));
        when(context.request()).thenReturn(request);
        when(context.response()).thenReturn(response);
        when(context.queryParams()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(response.setStatusCode(anyInt())).thenReturn(response);
        when(request.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(request.params()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(request.method()).thenReturn(HttpMethod.GET);
        when(request.absoluteURI()).thenReturn("http://api.execute-api.us-east-1.amazonaws.com/prod");
        when(request.path()).thenReturn("/prod");
        when(request.toWebSocket()).thenReturn(Promise.<ServerWebSocket>promise().future());
        Api api = new Api();
        api.setProtocolType("WEBSOCKET");
        api.setRouteSelectionExpression("$request.body.action");
        when(apiService.getApi(REGION, "api")).thenReturn(api);
        when(apiService.getStage(REGION, "api", "prod")).thenReturn(new Stage());
        when(apiService.getIntegration(REGION, "api", "integration")).thenReturn(integration);
    }

    private void verified(Result result) {
        when(sigV4.authorize(any(), anyString(), any(ExecuteApiSigV4Authorizer.Request.class), any()))
                .thenReturn(result);
    }

    private Route connectRoute(String authorizationType) {
        Route route = new Route();
        route.setRouteKey("$connect");
        route.setAuthorizationType(authorizationType);
        when(apiService.findRouteByKey(REGION, "api", "$connect")).thenReturn(route);
        return route;
    }

    private void upgrade() {
        try {
            Method method = WebSocketHandler.class.getDeclaredMethod("processUpgrade", RoutingContext.class,
                    String.class, String.class, String.class, String.class);
            method.setAccessible(true);
            method.invoke(handler, context, "api", "prod", REGION, null);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    /** Runs the upgrade and gives the record it registered with the manager. */
    private ConnectionInfo upgraded() {
        upgrade();
        ArgumentCaptor<ConnectionInfo> record = ArgumentCaptor.forClass(ConnectionInfo.class);
        verify(connections).register(anyString(), record.capture());
        return record.getValue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anIamAuthorizedConnectIsCheckedWithTheUpgradesOwnTlsStateAndItsCallerKept(boolean overTls) {
        connectRoute("AWS_IAM");
        verified(new Result(null, null, CALLER, CREDENTIAL));
        when(request.isSSL()).thenReturn(overTls);

        ConnectionInfo record = upgraded();

        ArgumentCaptor<RequestConnection> checked = ArgumentCaptor.forClass(RequestConnection.class);
        verify(resourcePolicy).webSocketRouteRefusal(eq("aws"), eq(REGION), eq(ACCOUNT), eq("api"), eq("prod"),
                eq("$connect"), eq("AWS4-HMAC-SHA256 Credential=" + CREDENTIAL), checked.capture());
        assertEquals(overTls, checked.getValue().secure());
        assertEquals("127.0.0.1", checked.getValue().sourceIp());
        assertSame(CALLER, record.callerIdentity());
        assertTrue(record.callerIdentityRequired());
        assertEquals("api", record.getApiId());
        assertEquals("prod", record.getStageName());
    }

    @Test
    void anIamAuthorizedConnectItsCallerMayNotMakeIsRefusedAndNothingIsRegistered() {
        connectRoute("AWS_IAM");
        verified(new Result(null, null, CALLER, CREDENTIAL));
        when(resourcePolicy.webSocketRouteRefusal(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn("User: " + CALLER.userArn() + " is not authorized");

        upgrade();

        verify(response).setStatusCode(403);
        verify(request, never()).toWebSocket();
        verifyNoInteractions(connections);
    }

    /** "When you use IAM authorization, you must sign requests with SigV4": with IAM enforcement off as well. */
    @Test
    void anIamAuthorizedConnectNeedsAValidSignatureWithIamEnforcementOff() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        connectRoute("AWS_IAM");
        verified(new Result(Failure.MISMATCH, "signature does not match", null));

        upgrade();

        verify(response).setStatusCode(403);
        verify(request, never()).toWebSocket();
        verifyNoInteractions(connections, resourcePolicy);
    }

    @Test
    void anUnsignedUpgradeOfARouteThatAsksForNoCallerNeedsNoneOnTheRecord() {
        verified(new Result(Failure.MISSING, "unsigned fixture", null));

        ConnectionInfo record = upgraded();

        assertNull(record.callerIdentity());
        assertFalse(record.callerIdentityRequired());
        verifyNoInteractions(resourcePolicy);
    }

    @Test
    void whatTheAuthorizerReturnedIsKeptOnTheRecordTheUpgradeRegisters() {
        Route route = connectRoute("CUSTOM");
        route.setAuthorizerId("auth");
        route.setTarget("integrations/integration");
        verified(new Result(Failure.MISSING, "unsigned fixture", null));
        Map<String, String> returned = Map.of("principalId", "user", "tenant", "7");
        when(authorizer.invokeAndEvaluate(any(ConnectionInfo.class), eq("auth"), anyMap(), anyMap(),
                any(RequestConnection.class), anyMap()))
                .thenReturn(WebSocketAuthorizerService.AuthorizerResult.allow(returned, null, 3));
        when(invoker.invoke(eq(REGION), eq("api"), eq("prod"), eq("$connect"), same(integration),
                nullable(String.class), anyMap(), anyMap(), anyMap()))
                .thenReturn(new WebSocketIntegrationInvoker.IntegrationResult(200, null, null, Map.of()));

        ConnectionInfo record = upgraded();

        assertEquals(returned, record.getAuthorizer());
        ArgumentCaptor<ConnectionInfo> asked = ArgumentCaptor.forClass(ConnectionInfo.class);
        verify(authorizer).invokeAndEvaluate(asked.capture(), eq("auth"), anyMap(), anyMap(),
                any(RequestConnection.class), anyMap());
        assertSame(record, asked.getValue());
    }
}
