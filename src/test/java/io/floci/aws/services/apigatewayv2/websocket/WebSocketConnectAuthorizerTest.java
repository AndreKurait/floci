package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A {@code $connect} route under CUSTOM authorization runs its Lambda REQUEST authorizer whether or not the route has an
 * integration: one without an integration is refused when its authorizer refuses, and connects only when it allows.
 */
class WebSocketConnectAuthorizerTest {

    private final WebSocketAuthorizerService authorizerService = mock(WebSocketAuthorizerService.class);
    private final Vertx vertx = mock(Vertx.class);
    private final RoutingContext ctx = mock(RoutingContext.class);
    private final HttpServerResponse response = mock(HttpServerResponse.class);
    private final ConnectionInfo connection =
            new ConnectionInfo("connection", "api", "test", "us-east-1", 0, 0, "127.0.0.1", "agent");
    private WebSocketHandler handler;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        when(vertx.executeBlocking(any(Callable.class))).thenAnswer(invocation -> {
            try {
                return Future.succeededFuture(((Callable<Object>) invocation.getArgument(0)).call());
            } catch (Exception e) {
                return Future.failedFuture(e);
            }
        });
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(ctx.request()).thenReturn(request);
        when(ctx.queryParams()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(ctx.response()).thenReturn(response);
        when(response.setStatusCode(anyInt())).thenReturn(response);
        handler = spy(new WebSocketHandler(null, null, null, null, null, null, authorizerService, null,
                mock(EmulatorConfig.class), null, vertx, null, null, null));
        doNothing().when(handler).completeUpgrade(any(), any());
    }

    @Test
    void aCustomConnectRouteWithNoIntegrationIsRefusedWhenItsAuthorizerRefuses() {
        when(authorizerService.invokeAndEvaluate(eq(connection), eq("auth"), any(), any(), any(), any()))
                .thenReturn(WebSocketAuthorizerService.AuthorizerResult.deny());

        handler.connect(ctx, customRoute(), connection, null, Map.of());

        verify(response).setStatusCode(403);
        verify(response).end(startsWith("{\"message\":\"Forbidden\",\"connectionId\":\""));
        verify(handler, never()).completeUpgrade(any(), any());
    }

    @Test
    void aCustomConnectRouteWithNoIntegrationConnectsWhenItsAuthorizerAllows() {
        when(authorizerService.invokeAndEvaluate(eq(connection), eq("auth"), any(), any(), any(), any()))
                .thenReturn(WebSocketAuthorizerService.AuthorizerResult.allow(Map.of("principalId", "user"), null, 0));

        handler.connect(ctx, customRoute(), connection, null, Map.of());

        verify(handler).completeUpgrade(ctx, connection);
        assertEquals(Map.of("principalId", "user"), connection.getAuthorizer());
        verify(response, never()).setStatusCode(anyInt());
    }

    /** A route under CUSTOM authorization that names no authorizer is refused, and its authorizer is not asked. */
    @Test
    void aCustomConnectRouteNamingNoAuthorizerIsRefused() {
        Route route = customRoute();
        route.setAuthorizerId(null);

        handler.connect(ctx, route, connection, null, Map.of());

        verify(response).setStatusCode(500);
        verify(response).end(startsWith("{\"message\":\"Internal server error\",\"connectionId\":\""));
        verify(handler, never()).completeUpgrade(any(), any());
        verifyNoInteractions(authorizerService);
    }

    /** A route whose authorizer no longer exists is refused: the lookup fails, and the upgrade does not complete. */
    @Test
    void aCustomConnectRouteWhoseAuthorizerIsGoneIsRefused() {
        when(authorizerService.invokeAndEvaluate(eq(connection), eq("auth"), any(), any(), any(), any()))
                .thenThrow(new AwsException("NotFoundException", "Authorizer not found", 404));

        handler.connect(ctx, customRoute(), connection, null, Map.of());

        verify(response).setStatusCode(500);
        verify(response).end(startsWith("{\"message\":\"Internal server error\",\"connectionId\":\""));
        verify(handler, never()).completeUpgrade(any(), any());
    }

    private static Route customRoute() {
        Route route = new Route();
        route.setRouteKey("$connect");
        route.setAuthorizationType("CUSTOM");
        route.setAuthorizerId("auth");
        return route;
    }

    /** A $connect route stored with a type a WebSocket route does not have is refused, and nothing connects. */
    @Test
    void aStoredJwtConnectRouteIsRefusedNotConnected() {
        Route route = customRoute();
        route.setAuthorizationType("JWT");

        handler.connect(ctx, route, connection, null, Map.of());

        verify(response).setStatusCode(500);
        verify(response).end(startsWith("{\"message\":\"Internal server error\",\"connectionId\":\""));
        verify(handler, never()).completeUpgrade(any(), any());
        verifyNoInteractions(authorizerService);
    }
}
