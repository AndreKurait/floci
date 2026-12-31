package io.floci.aws.services.apigateway;

import io.floci.aws.services.apigateway.model.GatewayResponse;
import io.floci.aws.services.apigateway.model.GatewayResponseType;
import io.floci.aws.services.apigateway.model.IntegrationResponse;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.lambda.launcher.HostStartFailure;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/** What the client of a REST API gets when the host could not start the function: the same as for a function error. */
class RestIntegrationHostFailureTest extends RestExecuteFixture {

    private static final String REASON = "Failed to start Lambda container: Docker is not reachable (Connection refused)";

    @BeforeEach
    void theHostFailsTheStart() {
        when(roles.authorizeWithoutSourceContext(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString())).thenReturn(Decision.ALLOW);
        when(lambda.invokeTarget(anyString(), anyString(), any(byte[].class), any()))
                .thenThrow(new HostStartFailure(REASON));
    }

    @Test
    void aProxyIntegrationAnswers502WithoutTheReason() {
        try (Response response = call()) {
            assertEquals(502, response.getStatus());
            assertFalse(response.hasEntity());
            assertEquals("InternalServerErrorException", response.getHeaderString("x-amzn-ErrorType"));
        }
    }

    @Test
    void aProxyIntegrationUsesTheGatewayResponseThatIsSet() {
        GatewayResponse configured = new GatewayResponse();
        configured.setResponseType("DEFAULT_5XX");
        configured.setStatusCode("503");
        configured.setResponseParameters(Map.of(
                "gatewayresponse.header.Access-Control-Allow-Origin", "'https://app.example.com'"));
        when(gateway.resolveGatewayResponse(eq(REGION), eq("api"), eq(GatewayResponseType.INTEGRATION_FAILURE),
                eq(502)))
                .thenReturn(configured);

        try (Response response = call()) {
            assertEquals(503, response.getStatus());
            assertEquals("https://app.example.com", response.getHeaderString("Access-Control-Allow-Origin"));
            assertEquals("{\"message\":\"Internal server error\"}", response.getEntity());
        }
    }

    @Test
    void aSelectionPatternOnTheReasonStillMapsTheResponse() {
        integration.setType("AWS");
        integration.setUri(invocationOf(FUNCTION));
        IntegrationResponse mapped = new IntegrationResponse("503", "Failed to start Lambda container.*", Map.of(),
                Map.of());
        integration.setIntegrationResponses(Map.of("503", mapped));

        try (Response response = call()) {
            assertEquals(503, response.getStatus());
        }
    }
}
