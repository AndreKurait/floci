package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Drained;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Samples;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Scope;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Series;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.websocket.ConnectionInfo;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketConnectionManager;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Optional;

import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A message the {@code @connections} API posts to a client is a message sent from the API to a client, so it counts
 * in the {@code MessageCount} of the stage the client is connected to; a post that reaches no client, and a call that
 * posts nothing, count nowhere.
 */
class WebSocketPostToConnectionMetricsTest {

    private static final String REGION = "us-west-2";
    private static final String ACCOUNT = "111122223333";
    private static final Series STAGE = new Series(Scope.STAGE, null, null);

    private final ApiGatewayMetricsActivity metrics = new ApiGatewayMetricsActivity();
    private WebSocketConnectionManager connections;
    private HttpHeaders headers;
    private UriInfo uri;
    private ApiGatewayExecuteController controller;

    @BeforeEach
    void setUp() {
        ApiGatewayV2Service gateway = mock(ApiGatewayV2Service.class);
        when(gateway.hasWebSocketApi("api")).thenReturn(true);
        when(gateway.findApiOwner("api")).thenReturn(Optional.of(new ApiGatewayV2Service.ApiOwner(ACCOUNT, REGION)));
        connections = mock(WebSocketConnectionManager.class);
        when(connections.getConnectionInfo("connection")).thenReturn(
                new ConnectionInfo("connection", "api", "prod", REGION, 1, 2, "127.0.0.1", "test"));
        headers = mock(HttpHeaders.class);
        uri = mock(UriInfo.class);
        controller = new ApiGatewayExecuteController(null, null, gateway, null,
                new RegionResolver("us-east-1", "999999999999"), JacksonConfig.jsonMapper(), null, null, connections,
                null, null, new ApiGatewayExecuteRouteContext(), null, new RequestContext(), null, null, null,
                null, null, null, null, null, Clock.systemUTC(), allowing(ApiGatewayIntegrationAuthorizer.class),
                mock(ExecuteApiResourcePolicy.class), null, metrics);
    }

    @Test
    void aMessagePostedToAClientCountsInTheMessageCountOfItsStage() {
        assertEquals(200, post("connection"));

        List<Drained> drained = metrics.drain();

        assertEquals(1, drained.size());
        assertTrue(drained.getFirst().stage().webSocket());
        assertEquals(ACCOUNT, drained.getFirst().stage().accountId());
        assertEquals(REGION, drained.getFirst().stage().region());
        assertEquals("api", drained.getFirst().stage().apiId());
        assertEquals("prod", drained.getFirst().stage().stageName());
        Samples samples = drained.getFirst().series().get(STAGE).get("MessageCount");
        assertNotNull(samples);
        assertEquals(1, samples.count());
        assertEquals(1, samples.sum(), 0.001);
    }

    @Test
    void aPostToAClientThatIsGoneCountsNothing() {
        doThrow(new IllegalStateException("gone")).when(connections).sendMessage(anyString(), anyString());

        assertEquals(410, post("connection"));

        assertTrue(metrics.drain().isEmpty());
    }

    @Test
    void aPostToAConnectionOfAnotherStageCountsNothing() {
        when(connections.getConnectionInfo("connection")).thenReturn(
                new ConnectionInfo("connection", "api", "other", REGION, 1, 2, "127.0.0.1", "test"));

        assertEquals(410, post("connection"));

        assertTrue(metrics.drain().isEmpty());
    }

    @Test
    void readingAndClosingAConnectionCountNothing() {
        try (Response response = controller.handleGet(headers, uri, "api", "prod", "@connections/connection")) {
            assertEquals(200, response.getStatus());
        }
        try (Response response = controller.handleDelete(headers, uri, "api", "prod", "@connections/connection",
                new byte[0])) {
            assertEquals(204, response.getStatus());
        }

        assertTrue(metrics.drain().isEmpty());
    }

    private int post(String connectionId) {
        try (Response response = controller.handlePost(headers, uri, "api", "prod", "@connections/" + connectionId,
                "hello".getBytes(StandardCharsets.UTF_8))) {
            return response.getStatus();
        }
    }
}
