package io.floci.aws.services.apigateway;

import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.Route;
import jakarta.ws.rs.core.Response;

import java.net.URI;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The HTTP API {@code api}, whose route {@code GET /items} invokes the function with a role. */
class HttpExecuteFixture extends ExecuteApiFixture {
    final ApiGatewayV2Service gateway = mock(ApiGatewayV2Service.class);
    final Api api = new Api();
    final Integration integration = new Integration();
    final Route route = new Route();
    private ApiGatewayExecuteController controller;

    HttpExecuteFixture() {
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/api/prod/items"));
        integration.setIntegrationType("AWS_PROXY");
        integration.setIntegrationUri("backend:live");
        integration.setCredentialsArn(ROLE);
        integration.setPayloadFormatVersion("2.0");
        route.setRouteKey("GET /items");
        route.setAuthorizationType("NONE");
        route.setTarget("integrations/backend");
        when(gateway.getApi(REGION, "api")).thenReturn(api);
        when(gateway.findMatchingRoute(REGION, "api", "GET", "/items")).thenReturn(route);
        when(gateway.getIntegration(REGION, "api", "backend")).thenReturn(integration);
    }

    ApiGatewayExecuteController controller() {
        if (controller == null) {
            ApiGatewayExecuteRouteContext context = new ApiGatewayExecuteRouteContext();
            context.routeToHttpApi(REGION);
            controller = controller(null, gateway, context);
        }
        return controller;
    }

    @Override
    Response call() {
        return controller().handleGet(headers, uri, "api", "prod", "items");
    }
}
