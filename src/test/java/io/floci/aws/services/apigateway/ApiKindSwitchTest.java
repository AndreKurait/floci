package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.services.apigateway.model.RestApi;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.websocket.ConnectionInfo;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketConnectionManager;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Clock;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** REST APIs have one switch, HTTP and WebSocket APIs another. */
class ApiKindSwitchTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "111122223333";

    private final ServiceConfigAccess services = mock(ServiceConfigAccess.class);
    private ApiGatewayExecuteController controller;

    @BeforeEach
    void setUp() {
        ApiGatewayService restApis = mock(ApiGatewayService.class);
        when(restApis.resolveRestApiRegion(REGION, "rest")).thenReturn(REGION);
        when(restApis.getRestApi(any(), eq("http")))
                .thenThrow(new AwsException("NotFoundException", "Invalid API identifier specified", 404));
        when(restApis.getRestApi(REGION, "rest")).thenReturn(new RestApi());
        when(restApis.stageWithResponseCache(REGION, "rest", "prod"))
                .thenThrow(new AwsException("NotFoundException", "Invalid stage identifier specified", 404));

        ApiGatewayV2Service httpApis = mock(ApiGatewayV2Service.class);
        ApiGatewayV2Service.ApiOwner owner = new ApiGatewayV2Service.ApiOwner(ACCOUNT, REGION);
        when(httpApis.findApiOwner("http")).thenReturn(Optional.of(owner));
        when(httpApis.findApiOwner("socket")).thenReturn(Optional.of(owner));
        when(httpApis.getApi(REGION, "http")).thenReturn(new Api());
        when(httpApis.hasWebSocketApi("socket")).thenReturn(true);
        WebSocketConnectionManager connections = mock(WebSocketConnectionManager.class);
        when(connections.getConnectionInfo("id"))
                .thenReturn(new ConnectionInfo("id", "socket", "prod", REGION, 0, 0, "127.0.0.1", "test"));

        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        ApiGatewayExecuteRouteContext route = new ApiGatewayExecuteRouteContext(null, null, null, null, services);
        controller = new ApiGatewayExecuteController(restApis, null, httpApis, null, regions,
                new ObjectMapper(), null, null, connections, null, null, route, null, new RequestContext(), null, null,
                null, null, null, null, null, null, Clock.systemUTC(), mock(ApiGatewayIntegrationAuthorizer.class),
                mock(ExecuteApiResourcePolicy.class));
    }

    /** The REST and the HTTP API have no stage and no route, so their own answer is a 404. */
    @ParameterizedTest
    @CsvSource({"rest, items, apigateway, apigatewayv2, 404",
            "http, items, apigatewayv2, apigateway, 404",
            "socket, @connections/id, apigatewayv2, apigateway, 200"})
    void anApiFollowsTheSwitchOfItsOwnKind(String api, String path, String own, String other, int answer) {
        when(services.isEnabled(other)).thenReturn(true);
        try (Response refused = get(api, path)) {
            assertEquals(400, refused.getStatus());
            assertEquals("ServiceNotAvailableException", refused.getHeaderString("X-Amzn-Errortype"));
            assertEquals(new AwsErrorResponse("ServiceNotAvailableException", "Service " + own + " is not enabled."),
                    refused.getEntity());
        }

        when(services.isEnabled(other)).thenReturn(false);
        when(services.isEnabled(own)).thenReturn(true);
        try (Response answered = get(api, path)) {
            assertEquals(answer, answered.getStatus());
        }
    }

    private Response get(String api, String path) {
        UriInfo uri = mock(UriInfo.class);
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/" + api + "/prod/" + path));
        return controller.handleGet(mock(HttpHeaders.class), uri, api, "prod", path);
    }
}
