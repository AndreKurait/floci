package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer.CallerIdentity;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketAuthorizerService.AuthorizerResult;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketIntegrationInvoker.IntegrationResult;
import io.floci.aws.testutil.LogCapture;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.*;

class WebSocketHandlerFailureTest extends WebSocketHandlerFixture {
    private static final CallerIdentity CALLER = new CallerIdentity("AKIAEXAMPLE", ACCOUNT,
            "arn:aws:iam::" + ACCOUNT + ":user/caller", "AIDAEXAMPLE");

    private final RuntimeException failure =
            new IllegalStateException("callback failure", new IllegalArgumentException("underlying failure"));

    @BeforeEach
    void setUp() {
        tasksWait = true;
        answering(200, null);
    }

    /** WebSocket APIs belong to API Gateway V2, whatever the switch of the REST APIs says. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void webSocketRoutesAreRegisteredOnlyWithApiGatewayV2Enabled(boolean enabled) {
        when(config.hostname()).thenReturn(Optional.empty());
        when(config.services().apigateway().enabled()).thenReturn(!enabled);
        when(config.services().apigatewayv2().enabled()).thenReturn(enabled);
        Router router = mock(Router.class, RETURNS_DEEP_STUBS);

        newHandler().init(router);

        int registered = enabled ? 1 : 0;
        verify(router, times(registered)).route();
        verify(router, times(registered)).route("/ws/*");
        verify(router, times(registered)).route("/:stage");
    }

    @Test
    void authorizerFailureRejectsUpgradeAndRetainsCause() {
        authorize(routeWithIntegration("$connect"));
        when(authorization(authorizer)).thenThrow(failure);

        List<LogRecord> records = refusedUpgrade();

        verifyNoInteractions(invoker);
        authorization(verify(authorizer));
        assertCause(records, "Lambda authorizer invocation failed for API {0}: {1}", "api", failure.getMessage());
    }

    @Test
    void connectFailureRejectsUpgradeAndRetainsCause() {
        routeWithIntegration("$connect");
        when(invocation()).thenThrow(failure);

        List<LogRecord> records = refusedUpgrade();

        verifyInvocation("$connect");
        assertCause(records, "$connect integration invocation failed for API {0}: {1}", "api", failure.getMessage());
    }

    @Test
    void messageFailureSendsErrorFrameAndRetainsCause() {
        routeWithIntegration("$default");
        when(invocation()).thenThrow(failure);
        List<LogRecord> records = LogCapture.captureFromThisThread(WebSocketHandler.class, () -> {
            message();
            verifyNoInteractions(socket, invoker);
            completeTask();
        });
        verify(connections).updateLastActiveAt("connection");
        verifyInvocation("$default");
        assertErrorFrame();
        assertCause(records, "Integration invocation failed for route {0} on connection {1}: {2}",
                "$default", "connection", failure.getMessage());
    }

    @ParameterizedTest
    @CsvSource({"500,Invalid permissions on Lambda function", "200,Unhandled"})
    void modeledInvocationFailureSendsAnOpaqueErrorFrame(int status, String functionError) {
        routeWithIntegration("$default");
        when(invocation()).thenReturn(new IntegrationResult(status, "private details", functionError));
        List<LogRecord> records = LogCapture.captureFromThisThread(WebSocketHandler.class, () -> {
            message();
            completeTask();
        });
        assertFalse(assertErrorFrame().contains("private details"));
        assertNoFailureWarning(records);
    }

    @Test
    void explicitlyMappedFunctionErrorKeepsItsRouteResponseBody() {
        routeWithIntegration("$default").setRouteResponseSelectionExpression("$default");
        when(invocation()).thenReturn(new IntegrationResult(200, "{\"body\":\"mapped\"}", "Handled"));
        message();
        completeTask();
        verify(socket).writeTextMessage("mapped");
    }

    @Test
    void disconnectFailureRetainsCauseAfterImmediateUnregistration() {
        when(invocation()).thenThrow(failure);

        List<LogRecord> records = disconnected();

        assertCause(records, "Error invoking $disconnect route for connection {0}: {1}",
                "connection", failure.getMessage());
    }

    /** What the $connect integration refuses with reaches the client: its status and its body. */
    @Test
    void connectRefusalKeepsTheIntegrationsStatusAndBody() {
        routeWithIntegration("$connect");
        answering(403, "denied");

        upgrade();
        completeTask();

        verify(response).setStatusCode(403);
        verify(response).end("denied");
        verify(request, never()).toWebSocket();
    }

    @Test
    void modeledAuthorizerDenialDoesNotInvokeOrLogFailure() {
        authorize(routeWithIntegration("$connect"));
        when(authorization(authorizer)).thenReturn(new AuthorizerResult(false, 403, Map.of(), null, 0));
        List<LogRecord> records = LogCapture.captureFromThisThread(WebSocketHandler.class, () -> {
            upgrade();
            completeTask();
            assertRefused(403, "Forbidden");
            verifyNoInteractions(invoker, connections);
        });
        assertNoFailureWarning(records);
    }

    @Test
    void successfulDisconnectKeepsImmediateCleanupWithoutFailureWarning() {
        assertNoFailureWarning(disconnected());
    }

    /**
     * The caller an upgrade verified is read from the manager's record where a message or a close invokes an
     * integration. A connection the manager no longer holds, as after a reset, is invoked as needing a caller and
     * having none, whatever its own record still carries, so an integration that acts as its caller is refused
     * rather than run as a caller no longer known.
     */
    @Test
    void aConnectionTheManagerLostInvokesItsIntegrationsWithNoCallerAndNeedingOne() {
        when(connections.getConnectionInfo("connection")).thenReturn(null);

        assertASignedConnectionsIntegrationsActAs(null);
    }

    /** The control: while the manager holds the record, its integrations are invoked as the caller it carries. */
    @Test
    void aConnectionTheManagerHoldsInvokesItsIntegrationsAsItsCaller() {
        assertASignedConnectionsIntegrationsActAs(CALLER);
    }

    private void assertASignedConnectionsIntegrationsActAs(CallerIdentity expected) {
        List<String> routes = List.of("$default", "$disconnect");
        routes.forEach(this::routeWithIntegration);
        held.callerIdentity(CALLER);

        message();
        close();
        for (Callable<Object> task : tasks) {
            assertDoesNotThrow(task::call);
        }

        for (String routeKey : routes) {
            verify(invoker).invoke(eq(REGION), eq("api"), eq("prod"), eq(routeKey), same(integration),
                    nullable(String.class), anyMap(), anyMap(), anyMap(), same(expected));
        }
        verifyNoMoreInteractions(invoker);
    }

    /** The log of an upgrade that is answered with a 500 once its blocking work failed, and not before. */
    private List<LogRecord> refusedUpgrade() {
        return LogCapture.captureFromThisThread(WebSocketHandler.class, () -> {
            upgrade();
            verifyNoInteractions(response, invoker, connections);
            completeTask();
            assertRefused(500, "Internal server error");
            verifyNoInteractions(connections);
        });
    }

    /** The log of a close whose connection is gone, once, before its integration is asked. */
    private List<LogRecord> disconnected() {
        routeWithIntegration("$disconnect");
        List<LogRecord> records = LogCapture.captureFromThisThread(WebSocketHandler.class, () -> {
            close();
            verify(connections).unregister("connection");
            verifyNoInteractions(invoker);
            completeTask();
            verify(connections, times(1)).unregister("connection");
            verifyNoInteractions(socket);
        });
        verifyInvocation("$disconnect");
        return records;
    }

    private void verifyInvocation(String routeKey) {
        verify(invoker).invoke(eq(REGION), eq("api"), eq("prod"), eq(routeKey),
                same(integration), nullable(String.class), anyMap(), anyMap(), anyMap());
    }

    private String assertErrorFrame() {
        ArgumentCaptor<String> frame = ArgumentCaptor.forClass(String.class);
        verify(socket).writeTextMessage(frame.capture());
        JsonNode json = mapper.readTree(frame.getValue());
        assertEquals("Internal server error", json.path("message").asText());
        assertEquals("connection", json.path("connectionId").asText());
        assertFalse(json.path("requestId").asText().isBlank());
        return frame.getValue();
    }

    private void assertCause(List<LogRecord> records, String template, Object... parameters) {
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
