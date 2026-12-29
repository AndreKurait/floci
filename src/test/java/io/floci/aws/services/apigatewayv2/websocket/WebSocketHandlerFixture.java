package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.ExecuteApiResourcePolicy;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer.Failure;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer.Result;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.model.Stage;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketAuthorizerService.AuthorizerResult;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketIntegrationInvoker.IntegrationResult;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.ServerWebSocket;
import io.vertx.ext.web.RoutingContext;
import org.junit.jupiter.api.BeforeEach;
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
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A {@link WebSocketHandler} over mocks, for the WebSocket API {@code api} and its stage {@code prod}: IAM enforcement
 * is on, the upgrade request is unsigned, and the handler's blocking work runs at once or, for a test that looks at
 * what happens before it, when {@link #completeTask} says so.
 */
abstract class WebSocketHandlerFixture {
    static final String REGION = "us-east-1";
    static final String ACCOUNT = "000000000000";

    final ApiGatewayV2Service apiService = mock(ApiGatewayV2Service.class);
    final WebSocketConnectionManager connections = mock(WebSocketConnectionManager.class);
    final WebSocketIntegrationInvoker invoker = mock(WebSocketIntegrationInvoker.class);
    final WebSocketAuthorizerService authorizer = mock(WebSocketAuthorizerService.class);
    final ExecuteApiSigV4Authorizer sigV4 = mock(ExecuteApiSigV4Authorizer.class);
    final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    final Vertx vertx = mock(Vertx.class);
    final RoutingContext context = mock(RoutingContext.class);
    final HttpServerRequest request = mock(HttpServerRequest.class);
    final HttpServerResponse response = mock(HttpServerResponse.class);
    final ServerWebSocket socket = mock(ServerWebSocket.class);
    final ObjectMapper mapper = JacksonConfig.jsonMapper();
    final Api api = new Api();
    final Integration integration = new Integration();
    /** The connection that messages and the close come in on. */
    final ConnectionInfo held = new ConnectionInfo("connection", "api", "prod", REGION, 0L, 0L, "127.0.0.1", "");
    final List<Callable<Object>> tasks = new ArrayList<>();
    private final List<Promise<Object>> completions = new ArrayList<>();

    /** What a test may set before it makes its handler again. */
    RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    ApiGatewayService restApis;
    ExecuteApiResourcePolicy resourcePolicy = mock(ExecuteApiResourcePolicy.class);
    Clock clock = Clock.systemUTC();
    ApiGatewayMetricsActivity metrics;

    boolean tasksWait;
    WebSocketHandler handler;

    @BeforeEach
    void setUpHandler() {
        when(config.hostname()).thenReturn(Optional.of("localhost"));
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(vertx.executeBlocking(any(Callable.class))).thenAnswer(invocation -> {
            Promise<Object> completion = Promise.promise();
            if (tasksWait) {
                tasks.add(invocation.getArgument(0));
                completions.add(completion);
            } else {
                complete(completion, invocation.getArgument(0));
            }
            return completion.future();
        });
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
        api.setProtocolType("WEBSOCKET");
        api.setRouteSelectionExpression("$request.body.action");
        when(apiService.getApi(REGION, "api")).thenReturn(api);
        when(apiService.getStage(REGION, "api", "prod")).thenReturn(new Stage());
        when(apiService.getIntegration(REGION, "api", "integration")).thenReturn(integration);
        held.callerIdentityRequired(false);
        when(connections.getConnectionInfo("connection")).thenReturn(held);
        verified(new Result(Failure.MISSING, "unsigned fixture", null));
        handler = newHandler();
    }

    WebSocketHandler newHandler() {
        return new WebSocketHandler(apiService, restApis, connections, mock(RouteSelectionEvaluator.class),
                mock(WebSocketProxyEventBuilder.class), invoker, authorizer, regions, config, mapper, vertx, sigV4,
                resourcePolicy, clock, new ProxyPeerAddresses(), metrics);
    }

    /** What the check of the upgrade request's signature finds. */
    void verified(Result result) {
        when(sigV4.authorize(eq(REGION), anyString(), any(ExecuteApiSigV4Authorizer.Request.class), any()))
                .thenReturn(result);
    }

    /** The API's route of this key, with no integration. */
    Route route(String key) {
        Route route = new Route();
        route.setRouteKey(key);
        when(apiService.findRouteByKey(REGION, "api", key)).thenReturn(route);
        return route;
    }

    Route routeWithIntegration(String key) {
        Route route = route(key);
        route.setTarget("integrations/integration");
        return route;
    }

    static void authorize(Route route) {
        route.setAuthorizationType("CUSTOM");
        route.setAuthorizerId("auth");
    }

    /** The authorizer's call for the upgrade, to be stubbed or, with {@code verify(authorizer)}, checked. */
    static AuthorizerResult authorization(WebSocketAuthorizerService authorizer) {
        return authorizer.invokeAndEvaluate(argThat(connection -> connection != null
                        && REGION.equals(connection.getRegion()) && "api".equals(connection.getApiId())
                        && "prod".equals(connection.getStageName())), eq("auth"), anyMap(), anyMap(),
                any(RequestConnection.class), anyMap());
    }

    /** The integration's call for any route, to be stubbed. */
    IntegrationResult invocation() {
        return invoker.invoke(eq(REGION), eq("api"), eq("prod"), anyString(), same(integration),
                nullable(String.class), anyMap(), anyMap(), anyMap());
    }

    void answering(int status, String body) {
        when(invocation()).thenReturn(new IntegrationResult(status, body, null, Map.of()));
    }

    /** Runs the one piece of blocking work that waits, and what follows it. */
    void completeTask() {
        assertEquals(1, tasks.size());
        complete(completions.getFirst(), tasks.getFirst());
    }

    private static void complete(Promise<Object> completion, Callable<Object> task) {
        Object result;
        try {
            result = task.call();
        } catch (Exception failure) {
            completion.fail(failure);
            return;
        }
        completion.complete(result);
    }

    /** Runs the {@code $connect} checks of this route alone, for {@link #held}. */
    void connect(Route route) {
        handler.connect(context, route, held, new RequestConnection("127.0.0.1", false, Map.of()), Map.of());
    }

    void upgrade() {
        invoke("processUpgrade", new Class<?>[]{RoutingContext.class, String.class, String.class, String.class,
                String.class}, context, "api", "prod", REGION, null);
    }

    void message() {
        invoke("onMessage", new Class<?>[]{ServerWebSocket.class, ConnectionInfo.class, String.class, boolean.class},
                socket, held, "{}", false);
    }

    void close() {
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

    void assertRefused(int status, String message) {
        verify(response).setStatusCode(status);
        verify(response).end(startsWith("{\"message\":\"" + message + "\",\"connectionId\":\""));
        verify(request, never()).toWebSocket();
        verify(connections, never()).register(anyString(), any());
    }

    /** {@link #held} is registered, and nothing was answered in the upgrade's place. */
    void assertConnected() {
        verify(connections).register("connection", held);
        verify(request).toWebSocket();
        verify(response, never()).setStatusCode(anyInt());
    }
}
