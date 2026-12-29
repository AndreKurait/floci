package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.services.apigateway.ExecuteApiResourcePolicy;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer.Failure;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer.Result;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.model.Stage;
import io.floci.aws.testutil.LogCapture;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.ServerWebSocket;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Method;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.*;

class WebSocketHandlerFailureTest {
    private static final String REGION = "us-east-1";
    private final ApiGatewayV2Service apiService = mock(ApiGatewayV2Service.class);
    private final WebSocketConnectionManager connections = mock(WebSocketConnectionManager.class);
    private final RouteSelectionEvaluator selection = mock(RouteSelectionEvaluator.class);
    private final WebSocketProxyEventBuilder events = mock(WebSocketProxyEventBuilder.class);
    private final WebSocketIntegrationInvoker invoker = mock(WebSocketIntegrationInvoker.class);
    private final WebSocketAuthorizerService authorizer = mock(WebSocketAuthorizerService.class);
    private final Vertx vertx = mock(Vertx.class);
    private final ExecuteApiSigV4Authorizer sigV4 = mock(ExecuteApiSigV4Authorizer.class);
    private final RoutingContext context = mock(RoutingContext.class);
    private final HttpServerRequest request = mock(HttpServerRequest.class);
    private final HttpServerResponse response = mock(HttpServerResponse.class);
    private final ServerWebSocket socket = mock(ServerWebSocket.class);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final List<Callable<Object>> tasks = new ArrayList<>();
    private final List<Promise<Object>> completions = new ArrayList<>();
    private final Integration integration = new Integration();
    private WebSocketHandler handler;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.hostname()).thenReturn(Optional.of("localhost"));
        handler = new WebSocketHandler(apiService, connections, selection, events, invoker,
                authorizer, mock(RegionResolver.class), config, mapper, vertx, sigV4,
                mock(ExecuteApiResourcePolicy.class), Clock.systemUTC());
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
        ConnectionInfo unsigned = new ConnectionInfo("connection", "api", "prod", REGION,
                0L, 0L, "127.0.0.1", "");
        unsigned.callerIdentityRequired(false);
        when(connections.getConnectionInfo("connection")).thenReturn(unsigned);
        when(context.request()).thenReturn(request);
        when(context.response()).thenReturn(response);
        when(response.setStatusCode(anyInt())).thenReturn(response);
        when(request.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(request.method()).thenReturn(HttpMethod.GET);
        when(request.absoluteURI()).thenReturn("http://api.execute-api.us-east-1.amazonaws.com/prod");
        when(request.path()).thenReturn("/prod");
        when(sigV4.authorize(any(), anyString(), any(ExecuteApiSigV4Authorizer.Request.class), any()))
                .thenReturn(new Result(Failure.MISSING, "unsigned fixture", null));
        when(request.params()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(context.queryParams()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        Api api = new Api();
        api.setProtocolType("WEBSOCKET");
        api.setRouteSelectionExpression("$request.body.action");
        when(apiService.getApi(REGION, "api")).thenReturn(api);
        when(apiService.getStage(REGION, "api", "prod")).thenReturn(new Stage());
        when(apiService.getIntegration(REGION, "api", "integration")).thenReturn(integration);
        when(invoker.invoke(eq(REGION), eq("api"), eq("prod"), anyString(),
                same(integration), nullable(String.class), anyMap(), anyMap(), anyMap()))
                .thenReturn(new WebSocketIntegrationInvoker.IntegrationResult(200, null, null, Map.of()));
    }

    /** WebSocket APIs belong to API Gateway V2, whatever the switch of the REST APIs says. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void webSocketRoutesAreRegisteredOnlyWithApiGatewayV2Enabled(boolean enabled) {
        EmulatorConfig switches = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(switches.hostname()).thenReturn(Optional.empty());
        when(switches.services().apigateway().enabled()).thenReturn(!enabled);
        when(switches.services().apigatewayv2().enabled()).thenReturn(enabled);
        Router router = mock(Router.class, RETURNS_DEEP_STUBS);

        new WebSocketHandler(apiService, connections, selection, events, invoker, authorizer,
                mock(RegionResolver.class), switches, mapper, vertx).init(router);

        int registered = enabled ? 1 : 0;
        verify(router, times(registered)).route();
        verify(router, times(registered)).route("/ws/*");
        verify(router, times(registered)).route("/:stage");
    }

    @Test
    void authorizerFailureRejectsUpgradeAndRetainsCause() {
        Route route = route("$connect");
        route.setAuthorizationType("CUSTOM");
        route.setAuthorizerId("auth");
        RuntimeException failure = failure();
        when(authorizer.invokeAndEvaluate(theUpgradesConnection(), eq("auth"),
                anyMap(), anyMap(), any(RequestConnection.class), anyMap())).thenThrow(failure);
        List<LogRecord> records = LogCapture.captureFromThisThread(WebSocketHandler.class, () -> {
            upgrade();
            verifyNoInteractions(response, invoker, connections);
            completeTask();
            verify(response).setStatusCode(500);
            verify(response).end(startsWith("{\"message\":\"Internal server error\",\"connectionId\":\""));
            verify(request, never()).toWebSocket();
            verifyNoInteractions(invoker, connections);
        });
        verify(authorizer).invokeAndEvaluate(theUpgradesConnection(), eq("auth"),
                anyMap(), anyMap(), any(RequestConnection.class), anyMap());
        assertCause(records, "Lambda authorizer invocation failed for API {0}: {1}", failure,
                "api", failure.getMessage());
    }

    @Test
    void connectFailureRejectsUpgradeAndRetainsCause() {
        route("$connect");
        RuntimeException failure = failure();
        failInvocation(failure);
        List<LogRecord> records = LogCapture.captureFromThisThread(WebSocketHandler.class, () -> {
            upgrade();
            verifyNoInteractions(response, invoker, connections);
            completeTask();
            verify(response).setStatusCode(500);
            verify(response).end(startsWith("{\"message\":\"Internal server error\",\"connectionId\":\""));
            verify(request, never()).toWebSocket();
            verifyNoInteractions(connections);
        });
        verifyInvocation("$connect");
        assertCause(records, "$connect integration invocation failed for API {0}: {1}", failure,
                "api", failure.getMessage());
    }

    @Test
    void messageFailureSendsErrorFrameAndRetainsCause() throws Exception {
        route("$default");
        RuntimeException failure = failure();
        failInvocation(failure);
        List<LogRecord> records = LogCapture.captureFromThisThread(WebSocketHandler.class, () -> {
            message();
            verifyNoInteractions(socket, invoker);
            completeTask();
        });
        verify(connections).updateLastActiveAt("connection");
        verifyInvocation("$default");
        ArgumentCaptor<String> frame = ArgumentCaptor.forClass(String.class);
        verify(socket).writeTextMessage(frame.capture());
        JsonNode json = mapper.readTree(frame.getValue());
        assertEquals("Internal server error", json.path("message").asText());
        assertEquals("connection", json.path("connectionId").asText());
        assertFalse(json.path("requestId").asText().isBlank());
        assertCause(records, "Integration invocation failed for route {0} on connection {1}: {2}",
                failure, "$default", "connection", failure.getMessage());
    }

    @ParameterizedTest
    @CsvSource({"500,Invalid permissions on Lambda function", "200,Unhandled"})
    void modeledInvocationFailureSendsAnOpaqueErrorFrame(int status, String functionError) throws Exception {
        route("$default");
        when(invoker.invoke(eq(REGION), eq("api"), eq("prod"), anyString(), same(integration),
                nullable(String.class), anyMap(), anyMap(), anyMap()))
                .thenReturn(new WebSocketIntegrationInvoker.IntegrationResult(status, "private details", functionError));
        List<LogRecord> records = LogCapture.captureFromThisThread(WebSocketHandler.class, () -> {
            message();
            completeTask();
        });
        ArgumentCaptor<String> frame = ArgumentCaptor.forClass(String.class);
        verify(socket).writeTextMessage(frame.capture());
        JsonNode json = mapper.readTree(frame.getValue());
        assertEquals("Internal server error", json.path("message").asText());
        assertEquals("connection", json.path("connectionId").asText());
        assertFalse(json.path("requestId").asText().isBlank());
        assertFalse(frame.getValue().contains("private details"));
        assertNoFailureWarning(records);
    }

    @Test
    void explicitlyMappedFunctionErrorKeepsItsRouteResponseBody() {
        route("$default").setRouteResponseSelectionExpression("$default");
        when(invoker.invoke(eq(REGION), eq("api"), eq("prod"), anyString(), same(integration),
                nullable(String.class), anyMap(), anyMap(), anyMap()))
                .thenReturn(new WebSocketIntegrationInvoker.IntegrationResult(200, "{\"body\":\"mapped\"}", "Handled"));
        message();
        completeTask();
        verify(socket).writeTextMessage("mapped");
    }

    @Test
    void disconnectFailureRetainsCauseAfterImmediateUnregistration() {
        route("$disconnect");
        RuntimeException failure = failure();
        failInvocation(failure);
        List<LogRecord> records = LogCapture.captureFromThisThread(WebSocketHandler.class, () -> {
            close();
            verify(connections).unregister("connection");
            verifyNoInteractions(invoker);
            completeTask();
            verify(connections, times(1)).unregister("connection");
            verifyNoInteractions(socket);
        });
        verifyInvocation("$disconnect");
        assertCause(records, "Error invoking $disconnect route for connection {0}: {1}", failure,
                "connection", failure.getMessage());
    }

    /** What the $connect integration refuses with reaches the client: its status and its body. */
    @Test
    void connectRefusalKeepsTheIntegrationsStatusAndBody() {
        route("$connect");
        when(invoker.invoke(eq(REGION), eq("api"), eq("prod"), anyString(),
                same(integration), nullable(String.class), anyMap(), anyMap(), anyMap()))
                .thenReturn(new WebSocketIntegrationInvoker.IntegrationResult(403, "denied", null, Map.of()));

        upgrade();
        completeTask();

        verify(response).setStatusCode(403);
        verify(response).end("denied");
        verify(request, never()).toWebSocket();
    }

    @Test
    void modeledAuthorizerDenialDoesNotInvokeOrLogFailure() {
        Route route = route("$connect");
        route.setAuthorizationType("CUSTOM");
        route.setAuthorizerId("auth");
        when(authorizer.invokeAndEvaluate(theUpgradesConnection(), eq("auth"),
                anyMap(), anyMap(), any(RequestConnection.class), anyMap()))
                .thenReturn(new WebSocketAuthorizerService.AuthorizerResult(false, 403, Map.of(), null, 0));
        List<LogRecord> records = LogCapture.captureFromThisThread(WebSocketHandler.class, () -> {
            upgrade();
            completeTask();
            verify(response).setStatusCode(403);
            verify(response).end(startsWith("{\"message\":\"Forbidden\",\"connectionId\":\""));
            verifyNoInteractions(invoker, connections);
        });
        assertNoFailureWarning(records);
    }

    @Test
    void successfulDisconnectKeepsImmediateCleanupWithoutFailureWarning() {
        route("$disconnect");
        List<LogRecord> records = LogCapture.captureFromThisThread(WebSocketHandler.class, () -> {
            close();
            verify(connections).unregister("connection");
            verifyNoInteractions(invoker);
            completeTask();
            verify(connections, times(1)).unregister("connection");
        });
        verifyInvocation("$disconnect");
        assertNoFailureWarning(records);
    }

    /**
     * The caller an upgrade verified is read from the manager's record where a message or a close invokes an
     * integration. A connection the manager no longer holds, as after a reset, is invoked as needing a caller and
     * having none, whatever its own record still carries, so an integration that acts as its caller is refused
     * rather than run as a caller no longer known.
     */
    @Test
    void aConnectionTheManagerLostInvokesItsIntegrationsWithNoCallerAndNeedingOne() {
        route("$default");
        route("$disconnect");
        ConnectionInfo held = signed();
        when(connections.getConnectionInfo("connection")).thenReturn(null);

        invoke("onMessage", new Class<?>[]{ServerWebSocket.class, ConnectionInfo.class, String.class, boolean.class},
                socket, held, "{}", false);
        invoke("onClose", new Class<?>[]{ServerWebSocket.class, ConnectionInfo.class}, socket, held);
        runTasks();

        for (String routeKey : List.of("$default", "$disconnect")) {
            verify(invoker).invoke(eq(REGION), eq("api"), eq("prod"), eq(routeKey), same(integration),
                    nullable(String.class), anyMap(), anyMap(), anyMap(), isNull());
        }
        verifyNoMoreInteractions(invoker);
    }

    /** The control: while the manager holds the record, its integrations are invoked as the caller it carries. */
    @Test
    void aConnectionTheManagerHoldsInvokesItsIntegrationsAsItsCaller() {
        route("$default");
        route("$disconnect");
        ConnectionInfo held = signed();
        when(connections.getConnectionInfo("connection")).thenReturn(held);

        invoke("onMessage", new Class<?>[]{ServerWebSocket.class, ConnectionInfo.class, String.class, boolean.class},
                socket, held, "{}", false);
        invoke("onClose", new Class<?>[]{ServerWebSocket.class, ConnectionInfo.class}, socket, held);
        runTasks();

        for (String routeKey : List.of("$default", "$disconnect")) {
            verify(invoker).invoke(eq(REGION), eq("api"), eq("prod"), eq(routeKey), same(integration),
                    nullable(String.class), anyMap(), anyMap(), anyMap(), same(held.callerIdentity()));
        }
        verifyNoMoreInteractions(invoker);
    }

    /** The record of a connection whose upgrade verified a caller and did not need one. */
    private static ConnectionInfo signed() {
        ConnectionInfo held = new ConnectionInfo("connection", "api", "prod", REGION, 0L, 0L, "127.0.0.1", "");
        held.callerIdentity(new ExecuteApiSigV4Authorizer.CallerIdentity("AKIAEXAMPLE", "000000000000",
                "arn:aws:iam::000000000000:user/caller", "AIDAEXAMPLE"));
        held.callerIdentityRequired(false);
        return held;
    }

    private void runTasks() {
        for (Callable<Object> task : tasks) {
            try {
                task.call();
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        }
    }

    private Route route(String key) {
        Route route = new Route();
        route.setRouteKey(key);
        route.setTarget("integrations/integration");
        when(apiService.findRouteByKey(REGION, "api", key)).thenReturn(route);
        return route;
    }

    private void failInvocation(RuntimeException failure) {
        when(invoker.invoke(eq(REGION), eq("api"), eq("prod"), anyString(),
                same(integration), nullable(String.class), anyMap(), anyMap(), anyMap()))
                .thenThrow(failure);
    }

    private void verifyInvocation(String routeKey) {
        verify(invoker).invoke(eq(REGION), eq("api"), eq("prod"), eq(routeKey),
                same(integration), nullable(String.class), anyMap(), anyMap(), anyMap());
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
                socket, connections.getConnectionInfo("connection"), "{}", false);
    }

    private void close() {
        invoke("onClose", new Class<?>[]{ServerWebSocket.class, ConnectionInfo.class},
                socket, connections.getConnectionInfo("connection"));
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

    /** Matches the record of the connection the upgrade is for: its Region, its API and its stage. */
    private static ConnectionInfo theUpgradesConnection() {
        return argThat(connection -> connection != null && REGION.equals(connection.getRegion())
                && "api".equals(connection.getApiId()) && "prod".equals(connection.getStageName()));
    }

    private static RuntimeException failure() {
        return new IllegalStateException("callback failure", new IllegalArgumentException("underlying failure"));
    }

    private static void assertCause(List<LogRecord> records, String template, RuntimeException failure,
                                    Object... parameters) {
        LogRecord warning = records.stream().filter(record -> template.equals(record.getMessage()))
                .findFirst().orElseThrow();
        assertArrayEquals(parameters, warning.getParameters());
        assertSame(failure, warning.getThrown());
        assertSame(failure.getCause(), warning.getThrown().getCause());
    }

    private static void assertNoFailureWarning(List<LogRecord> records) {
        assertTrue(records.stream().noneMatch(record -> record.getThrown() != null
                || record.getLevel().intValue() >= 900));
    }
}
