package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketAuthorizerService.AuthorizerResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A {@code $connect} route that requires an API key connects only a client that gives a key of the stage's usage plan. */
class WebSocketConnectApiKeyTest extends WebSocketHandlerFixture {
    private Route route;

    @BeforeEach
    void setUp() {
        restApis = mock(ApiGatewayService.class);
        when(restApis.resolveApiKey(REGION, "api", "prod", "valid"))
                .thenReturn(Optional.of(new ApiGatewayService.ResolvedApiKey("id", "valid", "plan")));
        handler = newHandler();
        api.setApiKeySelectionExpression("$request.header.x-api-key");
        route = route("$connect");
        route.setAuthorizationType("NONE");
        route.setApiKeyRequired(true);
    }

    @Test
    void aClientWithoutTheRequiredKeyIsRefused() {
        connect(route);

        assertRefused(403, "Forbidden");
    }

    @Test
    void aClientWithAnotherKeyIsRefused() {
        when(request.getHeader("x-api-key")).thenReturn("other");

        connect(route);

        assertRefused(403, "Forbidden");
    }

    @Test
    void aClientWithAKeyOfTheStageConnects() {
        when(request.getHeader("x-api-key")).thenReturn("valid");

        connect(route);

        assertConnected();
    }

    @Test
    void aRouteThatRequiresNoKeyConnectsAClientWithoutOne() {
        route.setApiKeyRequired(false);

        connect(route);

        assertConnected();
    }

    @Test
    void theHeaderIsNotReadWhenTheAuthorizerGivesTheKey() {
        authorizerReturnsKey(null);
        when(request.getHeader("x-api-key")).thenReturn("valid");

        connect(route);

        assertRefused(403, "Forbidden");
    }

    @Test
    void theKeyTheAuthorizerReturnsConnectsTheClient() {
        authorizerReturnsKey("valid");

        connect(route);

        assertConnected();
    }

    private void authorizerReturnsKey(String usageIdentifierKey) {
        api.setApiKeySelectionExpression("$context.authorizer.usageIdentifierKey");
        authorize(route);
        when(authorization(authorizer)).thenReturn(AuthorizerResult.allow(Map.of(), usageIdentifierKey, 0));
    }
}
