package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketAuthorizerService.AuthorizerResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A {@code $connect} route under CUSTOM authorization runs its Lambda REQUEST authorizer whether or not the route has an
 * integration: one without an integration is refused when its authorizer refuses, and connects only when it allows.
 */
class WebSocketConnectAuthorizerTest extends WebSocketHandlerFixture {
    private Route route;

    @BeforeEach
    void setUp() {
        route = route("$connect");
        authorize(route);
    }

    @Test
    void aCustomConnectRouteWithNoIntegrationIsRefusedWhenItsAuthorizerRefuses() {
        when(authorization(authorizer)).thenReturn(AuthorizerResult.deny());

        connect(route);

        assertRefused(403, "Forbidden");
    }

    @Test
    void aCustomConnectRouteWithNoIntegrationConnectsWhenItsAuthorizerAllows() {
        when(authorization(authorizer)).thenReturn(AuthorizerResult.allow(Map.of("principalId", "user"), null, 0));

        connect(route);

        assertConnected();
        assertEquals(Map.of("principalId", "user"), held.getAuthorizer());
    }

    /** A route under CUSTOM authorization that names no authorizer is refused, and its authorizer is not asked. */
    @Test
    void aCustomConnectRouteNamingNoAuthorizerIsRefused() {
        route.setAuthorizerId(null);

        connect(route);

        assertRefused(500, "Internal server error");
        verifyNoInteractions(authorizer);
    }

    /** A route whose authorizer no longer exists is refused: the lookup fails, and the upgrade does not complete. */
    @Test
    void aCustomConnectRouteWhoseAuthorizerIsGoneIsRefused() {
        when(authorization(authorizer)).thenThrow(new AwsException("NotFoundException", "Authorizer not found", 404));

        connect(route);

        assertRefused(500, "Internal server error");
    }

    /** A $connect route stored with a type a WebSocket route does not have is refused, and nothing connects. */
    @Test
    void aStoredJwtConnectRouteIsRefusedNotConnected() {
        route.setAuthorizationType("JWT");

        connect(route);

        assertRefused(500, "Internal server error");
        verifyNoInteractions(authorizer);
    }
}
