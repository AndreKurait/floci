package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.WebSocketMetric;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.WebSocketStage;
import io.floci.aws.services.apigateway.ExecuteApiResourcePolicy;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer.Failure;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer.Result;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.model.Stage;
import io.vertx.core.Future;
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
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Method;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.ignoreStubs;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * What the events of a WebSocket API stage add to the AWS/ApiGateway metrics the stage publishes: the connects and
 * messages it counts, the errors by who is at fault, and the latency of its integration; and what is not counted.
 */
class WebSocketApiMetricsTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final WebSocketStage STAGE = new WebSocketStage(ACCOUNT, REGION, "api", "prod");
    private static final long STARTED_AT = 7L;

    private final ApiGatewayV2Service apiService = mock(ApiGatewayV2Service.class);
    private final WebSocketConnectionManager connections = mock(WebSocketConnectionManager.class);
    private final WebSocketIntegrationInvoker invoker = mock(WebSocketIntegrationInvoker.class);
    private final WebSocketAuthorizerService authorizer = mock(WebSocketAuthorizerService.class);
    private final Vertx vertx = mock(Vertx.class);
    private final ExecuteApiSigV4Authorizer sigV4 = mock(ExecuteApiSigV4Authorizer.class);
    private final RoutingContext context = mock(RoutingContext.class);
    private final HttpServerRequest request = mock(HttpServerRequest.class);
    private final HttpServerResponse response = mock(HttpServerResponse.class);
    private final ServerWebSocket socket = mock(ServerWebSocket.class);
    private final ApiGatewayMetricsActivity metrics = mock(ApiGatewayMetricsActivity.class);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final List<Callable<Object>> tasks = new ArrayList<>();
    private final List<Promise<Object>> completions = new ArrayList<>();
    private final Integration integration = new Integration();
    private ConnectionInfo held;
    private WebSocketHandler handler;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.hostname()).thenReturn(Optional.of("localhost"));
        handler = new WebSocketHandler(apiService, null, connections, mock(RouteSelectionEvaluator.class),
                mock(WebSocketProxyEventBuilder.class), invoker, authorizer, new RegionResolver(REGION, ACCOUNT),
                config, mapper, vertx, sigV4, mock(ExecuteApiResourcePolicy.class), Clock.systemUTC(),
                new ProxyPeerAddresses(), metrics);
        when(metrics.webSocketIntegrationStarted()).thenReturn(STARTED_AT);
        when(vertx.executeBlocking(any(Callable.class))).thenAnswer(invocation -> {
            Callable<Object> task = invocation.getArgument(0);
            Promise<Object> completion = Promise.promise();
            tasks.add(task);
            completions.add(completion);
            return completion.future();
        });
        Map<String, Object> routingData = new HashMap<>();
        when(context.put(anyString(), any())).thenAnswer(invocation -> {
            routingData.put(invocation.getArgument(0), invocation.getArgument(1));
            return context;
        });
        when(context.get(anyString())).thenAnswer(invocation -> routingData.get(invocation.getArgument(0)));
        held = new ConnectionInfo("connection", "api", "prod", REGION, 0L, 0L, "127.0.0.1", "");
        held.callerIdentityRequired(false);
        held.accountId(ACCOUNT);
        when(connections.getConnectionInfo("connection")).thenReturn(held);
        when(context.request()).thenReturn(request);
        when(context.response()).thenReturn(response);
        when(response.setStatusCode(anyInt())).thenReturn(response);
        when(request.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(request.method()).thenReturn(HttpMethod.GET);
        when(request.absoluteURI()).thenReturn("http://api.execute-api.us-east-1.amazonaws.com/prod");
        when(request.path()).thenReturn("/prod");
        when(request.params()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(request.toWebSocket()).thenReturn(Future.succeededFuture(socket));
        when(context.queryParams()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(sigV4.authorize(any(), anyString(), any(ExecuteApiSigV4Authorizer.Request.class), any()))
                .thenReturn(new Result(Failure.MISSING, "unsigned fixture", null));
        Api api = new Api();
        api.setProtocolType("WEBSOCKET");
        api.setRouteSelectionExpression("$request.body.action");
        when(apiService.getApi(REGION, "api")).thenReturn(api);
        when(apiService.getStage(REGION, "api", "prod")).thenReturn(new Stage());
        when(apiService.getIntegration(REGION, "api", "integration")).thenReturn(integration);
        integration.setIntegrationType("AWS_PROXY");
        answering(200, null);
    }

    @Test
    void aConnectCountsOneMessageToTheConnectIntegrationAndItsLatency() {
        route("$connect");

        upgrade();
        completeTask();

        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.CONNECT_COUNT);
        verify(metrics).webSocketIntegrationFinished(STAGE, STARTED_AT);
        verifyNoMoreInteractions(ignoreStubs(metrics));
    }

    @Test
    void aConnectTheIntegrationRefusesCountsAsAnIntegrationError() {
        route("$connect");
        answering(403, null);

        upgrade();
        completeTask();

        verify(response).setStatusCode(403);
        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.CONNECT_COUNT);
        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.INTEGRATION_ERROR);
        verify(metrics).webSocketIntegrationFinished(STAGE, STARTED_AT);
        verifyNoMoreInteractions(ignoreStubs(metrics));
    }

    @Test
    void aConnectIntegrationThatCouldNotBeCalledCountsAsAnExecutionError() {
        route("$connect");
        failInvocation();

        upgrade();
        completeTask();

        verify(response).setStatusCode(500);
        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.CONNECT_COUNT);
        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.EXECUTION_ERROR);
        verify(metrics, never()).webSocketEvent(STAGE, WebSocketMetric.INTEGRATION_ERROR);
        verify(metrics, never()).webSocketIntegrationFinished(any(), anyLong());
    }

    @Test
    void aConnectIntegrationThatDoesNotExistCountsAsAnExecutionErrorAndNotAsAConnect() {
        route("$connect").setTarget("integrations/gone");
        when(apiService.getIntegration(REGION, "api", "gone"))
                .thenThrow(new AwsException("NotFoundException", "gone", 404));

        upgrade();

        verify(response).setStatusCode(500);
        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.EXECUTION_ERROR);
        verifyNoMoreInteractions(ignoreStubs(metrics));
    }

    @Test
    void aMockIntegrationHasNoIntegrationLatency() {
        route("$connect");
        integration.setIntegrationType("MOCK");

        upgrade();
        completeTask();

        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.CONNECT_COUNT);
        verify(metrics, never()).webSocketIntegrationFinished(any(), anyLong());
        verifyNoMoreInteractions(ignoreStubs(metrics));
    }

    @Test
    void aConnectWithNoIntegrationCountsNothing() {
        Route route = route("$connect");
        route.setTarget(null);

        upgrade();

        verifyNoMoreInteractions(ignoreStubs(metrics));
    }

    @Test
    void aConnectTheAuthorizerDeniesWithA4xxCountsAsAClientError() {
        authorizedRoute();
        when(authorizer.invokeAndEvaluate(any(ConnectionInfo.class), eq("auth"),
                anyMap(), anyMap(), any(RequestConnection.class), anyMap()))
                .thenReturn(new WebSocketAuthorizerService.AuthorizerResult(false, 403, Map.of(), null, 0));

        upgrade();
        completeTask();

        verify(response).setStatusCode(403);
        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.CLIENT_ERROR);
        verifyNoMoreInteractions(ignoreStubs(metrics));
    }

    @Test
    void aConnectWhoseAuthorizerFailedWith5xxCountsNowhere() {
        authorizedRoute();
        when(authorizer.invokeAndEvaluate(any(ConnectionInfo.class), eq("auth"),
                anyMap(), anyMap(), any(RequestConnection.class), anyMap()))
                .thenReturn(new WebSocketAuthorizerService.AuthorizerResult(false, 500, Map.of(), null, 0));

        upgrade();
        completeTask();

        verify(response).setStatusCode(500);
        verifyNoMoreInteractions(ignoreStubs(metrics));
    }

    @Test
    void aConnectWithoutTheRequiredApiKeyCountsAsAClientError() {
        route("$connect").setApiKeyRequired(true);

        upgrade();

        verify(response).setStatusCode(403);
        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.CLIENT_ERROR);
        verifyNoMoreInteractions(ignoreStubs(metrics));
    }

    @Test
    void aMessageCountsOnceAndItsIntegrationsLatency() {
        route("$default");

        message();
        completeTask();

        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.MESSAGE_COUNT);
        verify(metrics).webSocketIntegrationFinished(STAGE, STARTED_AT);
        verifyNoMoreInteractions(ignoreStubs(metrics));
    }

    @Test
    void aMessageThatTheIntegrationAnswersToTheClientCountsAgain() {
        route("$default").setRouteResponseSelectionExpression("$default");
        answering(200, "{\"body\":\"reply\"}");

        message();
        completeTask();

        verify(socket).writeTextMessage("reply");
        verify(metrics, times(2)).webSocketEvent(STAGE, WebSocketMetric.MESSAGE_COUNT);
        verify(metrics).webSocketIntegrationFinished(STAGE, STARTED_AT);
        verifyNoMoreInteractions(ignoreStubs(metrics));
    }

    @Test
    void aMessageNoRouteTakesCountsAsAMessageAndAsAClientError() {
        message();

        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.MESSAGE_COUNT);
        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.CLIENT_ERROR);
        verifyNoMoreInteractions(ignoreStubs(metrics));
    }

    @Test
    void aMessageWhoseIntegrationFailsWithAFunctionErrorCountsAsAnIntegrationError() {
        route("$default");
        when(invoker.invoke(eq(REGION), eq("api"), eq("prod"), anyString(), same(integration),
                nullable(String.class), anyMap(), anyMap(), anyMap()))
                .thenReturn(new WebSocketIntegrationInvoker.IntegrationResult(200, "private", "Unhandled"));

        message();
        completeTask();

        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.MESSAGE_COUNT);
        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.INTEGRATION_ERROR);
        verify(metrics).webSocketIntegrationFinished(STAGE, STARTED_AT);
        verifyNoMoreInteractions(ignoreStubs(metrics));
    }

    @Test
    void aMessageWhoseIntegrationAnswersWith5xxCountsAsAnIntegrationError() {
        route("$default");
        answering(502, null);

        message();
        completeTask();

        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.INTEGRATION_ERROR);
        verify(metrics, never()).webSocketEvent(STAGE, WebSocketMetric.EXECUTION_ERROR);
    }

    @Test
    void aMessageWhoseIntegrationCouldNotBeCalledCountsAsAnExecutionError() {
        route("$default");
        failInvocation();

        message();
        completeTask();

        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.MESSAGE_COUNT);
        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.EXECUTION_ERROR);
        verify(metrics, never()).webSocketEvent(STAGE, WebSocketMetric.INTEGRATION_ERROR);
        verify(metrics, never()).webSocketIntegrationFinished(any(), anyLong());
    }

    @Test
    void aDisconnectCountsItsIntegrationsLatencyAndNotAMessage() {
        route("$disconnect");

        close();
        completeTask();

        verify(metrics).webSocketIntegrationFinished(STAGE, STARTED_AT);
        verifyNoMoreInteractions(ignoreStubs(metrics));
    }

    @Test
    void aDisconnectIntegrationThatCouldNotBeCalledCountsAsAnExecutionError() {
        route("$disconnect");
        failInvocation();

        close();
        completeTask();

        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.EXECUTION_ERROR);
        verifyNoMoreInteractions(ignoreStubs(metrics));
    }

    @Test
    void aDisconnectIntegrationThatAnswersWithAnErrorCountsAsAnIntegrationError() {
        route("$disconnect");
        answering(500, null);

        close();
        completeTask();

        verify(metrics).webSocketEvent(STAGE, WebSocketMetric.INTEGRATION_ERROR);
        verify(metrics).webSocketIntegrationFinished(STAGE, STARTED_AT);
        verifyNoMoreInteractions(ignoreStubs(metrics));
    }

    @Test
    void aConnectionRecordedWithoutAnAccountCountsNothing() {
        route("$default");
        held.accountId(null);

        message();
        completeTask();

        verifyNoMoreInteractions(ignoreStubs(metrics));
    }

    private Route route(String key) {
        Route route = new Route();
        route.setRouteKey(key);
        route.setTarget("integrations/integration");
        when(apiService.findRouteByKey(REGION, "api", key)).thenReturn(route);
        return route;
    }

    private void authorizedRoute() {
        Route route = route("$connect");
        route.setAuthorizationType("CUSTOM");
        route.setAuthorizerId("auth");
    }

    private void answering(int status, String body) {
        when(invoker.invoke(eq(REGION), eq("api"), eq("prod"), anyString(), same(integration),
                nullable(String.class), anyMap(), anyMap(), anyMap()))
                .thenReturn(new WebSocketIntegrationInvoker.IntegrationResult(status, body, null, Map.of()));
    }

    private void failInvocation() {
        when(invoker.invoke(eq(REGION), eq("api"), eq("prod"), anyString(), same(integration),
                nullable(String.class), anyMap(), anyMap(), anyMap()))
                .thenThrow(new IllegalStateException("callback failure"));
    }

    private void completeTask() {
        assertEquals(1, tasks.size());
        Object result;
        try {
            result = tasks.getFirst().call();
        } catch (Exception failure) {
            completions.getFirst().fail(failure);
            return;
        }
        completions.getFirst().complete(result);
    }

    private void upgrade() {
        invoke("processUpgrade", new Class<?>[]{RoutingContext.class, String.class, String.class, String.class,
                String.class}, context, "api", "prod", REGION, null);
    }

    private void message() {
        invoke("onMessage", new Class<?>[]{ServerWebSocket.class, ConnectionInfo.class, String.class, boolean.class},
                socket, held, "{}", false);
    }

    private void close() {
        invoke("onClose", new Class<?>[]{ServerWebSocket.class, ConnectionInfo.class}, socket, held);
    }

    private void invoke(String name, Class<?>[] types, Object... arguments) {
        try {
            Method method = WebSocketHandler.class.getDeclaredMethod(name, types);
            method.setAccessible(true);
            method.invoke(handler, arguments);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }
}
