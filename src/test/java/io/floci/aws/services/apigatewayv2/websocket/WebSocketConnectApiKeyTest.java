package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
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
import java.util.Optional;
import java.util.concurrent.Callable;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A {@code $connect} route that requires an API key connects only a client that gives a key of the stage's usage plan. */
class WebSocketConnectApiKeyTest {

    private final WebSocketAuthorizerService authorizerService = mock(WebSocketAuthorizerService.class);
    private final HttpServerRequest request = mock(HttpServerRequest.class);
    private final HttpServerResponse response = mock(HttpServerResponse.class);
    private final RoutingContext ctx = mock(RoutingContext.class);
    private final Api api = new Api();
    private final Route route = new Route();
    private final ConnectionInfo connection =
            new ConnectionInfo("connection", "api", "test", "us-east-1", 0, 0, "127.0.0.1", "agent");
    private WebSocketHandler handler;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        Vertx vertx = mock(Vertx.class);
        when(vertx.executeBlocking(any(Callable.class))).thenAnswer(invocation ->
                Future.succeededFuture(((Callable<Object>) invocation.getArgument(0)).call()));
        when(request.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(ctx.request()).thenReturn(request);
        when(ctx.queryParams()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(ctx.response()).thenReturn(response);
        when(response.setStatusCode(anyInt())).thenReturn(response);
        ApiGatewayV2Service v2Service = mock(ApiGatewayV2Service.class);
        when(v2Service.getApi("us-east-1", "api")).thenReturn(api);
        ApiGatewayService apiGatewayService = mock(ApiGatewayService.class);
        when(apiGatewayService.resolveApiKey("us-east-1", "api", "test", "valid"))
                .thenReturn(Optional.of(new ApiGatewayService.ResolvedApiKey("id", "valid", "plan")));
        handler = spy(new WebSocketHandler(v2Service, apiGatewayService, null, null, null, null, authorizerService,
                null, mock(EmulatorConfig.class), null, vertx, null, null, null));
        doNothing().when(handler).completeUpgrade(any(), any());
        api.setApiKeySelectionExpression("$request.header.x-api-key");
        route.setRouteKey("$connect");
        route.setAuthorizationType("NONE");
        route.setApiKeyRequired(true);
    }

    @Test
    void aClientWithoutTheRequiredKeyIsRefused() {
        connect();

        assertRefused();
    }

    @Test
    void aClientWithAnotherKeyIsRefused() {
        when(request.getHeader("x-api-key")).thenReturn("other");

        connect();

        assertRefused();
    }

    @Test
    void aClientWithAKeyOfTheStageConnects() {
        when(request.getHeader("x-api-key")).thenReturn("valid");

        connect();

        assertConnected();
    }

    @Test
    void aRouteThatRequiresNoKeyConnectsAClientWithoutOne() {
        route.setApiKeyRequired(false);

        connect();

        assertConnected();
    }

    @Test
    void theHeaderIsNotReadWhenTheAuthorizerGivesTheKey() {
        authorize(null);
        when(request.getHeader("x-api-key")).thenReturn("valid");

        connect();

        assertRefused();
    }

    @Test
    void theKeyTheAuthorizerReturnsConnectsTheClient() {
        authorize("valid");

        connect();

        assertConnected();
    }

    private void authorize(String usageIdentifierKey) {
        api.setApiKeySelectionExpression("$context.authorizer.usageIdentifierKey");
        route.setAuthorizationType("CUSTOM");
        route.setAuthorizerId("auth");
        when(authorizerService.invokeAndEvaluate(any(), any(), any(), any(), any(), any()))
                .thenReturn(WebSocketAuthorizerService.AuthorizerResult.allow(Map.of(), usageIdentifierKey, 0));
    }

    private void connect() {
        handler.connect(ctx, route, connection, null, Map.of());
    }

    private void assertRefused() {
        verify(response).setStatusCode(403);
        verify(response).end(startsWith("{\"message\":\"Forbidden\",\"connectionId\":\""));
        verify(handler, never()).completeUpgrade(any(), any());
    }

    private void assertConnected() {
        verify(handler).completeUpgrade(ctx, connection);
        verify(response, never()).setStatusCode(anyInt());
    }
}
