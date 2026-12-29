package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamEnforcementFilter.CallerRefusal;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.websocket.ConnectionInfo;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * A call to a WebSocket API's {@code @connections} API is decided once, by
 * {@link ExecuteApiResourcePolicy#connectionsRefusal}: {@code execute-api:ManageConnections} on the call's ARN, which
 * names the connection, in the API owner's partition, Region and account. A refused call never reads or changes a
 * connection: it is a 403 {@code ForbiddenException} that precedes the payload limit and the lookup. An allowed call
 * over 128 KB is a 413, and a connection of another API, stage or Region is answered as gone.
 */
class ManageConnectionsIamTest extends ExecuteApiFixture {

    private static final String VERIFIED = "AWS4-HMAC-SHA256 Credential=key/20261221/us-west-2/execute-api/aws4_request";

    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private final ApiGatewayV2Service gateway = mock(ApiGatewayV2Service.class);
    private final ApiGatewayExecuteRouteContext routeContext = new ApiGatewayExecuteRouteContext();
    private final ConnectionInfo info = new ConnectionInfo("id", "api", "prod", "us-west-2", 0, 0, "127.0.0.1", "test");
    private ApiGatewayExecuteController controller;

    @BeforeEach
    void setUp() {
        when(gateway.hasWebSocketApi("api")).thenReturn(true);
        when(gateway.findApiOwner("api")).thenReturn(Optional.of(new ApiGatewayV2Service.ApiOwner(OWNER, "us-west-2")));
        when(connections.getConnectionInfo("id")).thenReturn(info);
        when(signature.authorize(any(), anyString(), any(), any(), any(), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(null, null,
                        new ExecuteApiSigV4Authorizer.CallerIdentity("key", OWNER, USER, "caller"),
                        "key/20261221/us-west-2/execute-api/aws4_request"));
        when(enforcement.enforces()).thenAnswer(invocation -> config.services().iam().enforcementEnabled());
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/prod/@connections/id"));
        policies = new ExecuteApiResourcePolicy(enforcement, mock(ApiGatewayService.class));
        account = "999999999999";
        controller = controller(null, gateway, routeContext);
    }

    private void refuse() {
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Optional.of(new CallerRefusal(USER,
                        "because no identity-based policy allows the execute-api:ManageConnections action", "no")));
    }

    private void allow() {
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Optional.empty());
    }

    @Test
    void deniedRequestNeverReadsOrMutatesConnection() {
        refuse();
        assertEquals(403, invoke("POST"));
        verifyNoInteractions(connections);
    }

    @Test
    void unverifiedRequestNeverReadsOrMutatesConnection() {
        when(signature.authorize(any(), anyString(), any(), any(), any(), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(ExecuteApiSigV4Authorizer.Failure.MISSING, "missing", null));
        assertEquals(403, invoke("POST"));
        verifyNoInteractions(connections);
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "GET", "DELETE"})
    void theCallIsDecidedOnceOnItsConnectionsArn(String method) {
        allow();
        assertEquals("DELETE".equals(method) ? 204 : 200, invoke(method));
        verify(enforcement, times(1)).signedCallerRefusalWithoutResourcePolicy(eq(VERIFIED),
                eq("execute-api:ManageConnections"),
                eq("arn:aws:execute-api:us-west-2:" + OWNER + ":api/prod/" + method + "/@connections/id"),
                eq(Map.of()));
    }

    @Test
    void theArnTakesThePartitionOfTheApiOwnersRegion() {
        allow();
        when(gateway.findApiOwner("api")).thenReturn(Optional.of(new ApiGatewayV2Service.ApiOwner(OWNER, "cn-north-1")));
        info.setRegion("cn-north-1");
        assertEquals(200, invoke("POST"));
        verify(enforcement).signedCallerRefusalWithoutResourcePolicy(eq(VERIFIED), eq("execute-api:ManageConnections"),
                eq("arn:aws-cn:execute-api:cn-north-1:" + OWNER + ":api/prod/POST/@connections/id"), anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "GET", "DELETE"})
    void methodGrantIsReevaluatedAfterRevocation(String method) {
        allow();
        assertEquals("DELETE".equals(method) ? 204 : 200, invoke(method));
        clearInvocations(connections);
        refuse();
        assertEquals(403, invoke(method));
        verifyNoInteractions(connections);
    }

    @ParameterizedTest
    @ValueSource(strings = {"api", "stage", "region", "gone"})
    void grantedArnCannotManageAnotherEndpointsConnection(String mismatch) {
        allow();
        switch (mismatch) {
            case "api" -> info.setApiId("other");
            case "stage" -> info.setStageName("other");
            case "region" -> info.setRegion("us-east-1");
            case "gone" -> when(connections.getConnectionInfo("id")).thenReturn(null);
            default -> throw new AssertionError(mismatch);
        }
        assertEquals(410, invoke("POST"));
        verify(connections, never()).sendMessage(anyString(), anyString());
        verify(connections, never()).closeConnection(anyString());
    }

    @Test
    void optionalIamPreservesUnsignedAccessToOwnedConnection() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        when(signature.authorize(any(), anyString(), any(), any(), any(), any()))
                .thenReturn(new ExecuteApiSigV4Authorizer.Result(null, null, null));
        assertEquals(200, invoke("POST"));
        verify(connections).sendMessage("id", "hello");
        verifyNoInteractions(signature);
    }

    @Test
    void originalSignedPathAndPayloadReachVerifier() {
        allow();
        routeContext.recordSignedRequestPath("/prod/%40connections/id");
        assertEquals(200, invoke("POST"));
        verify(signature).authorize(any(), eq("POST"), same(headers), same(uri),
                eq("hello".getBytes(StandardCharsets.UTF_8)), eq("/prod/%40connections/id"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "DELETE"})
    void verifiedCallerNeedsManageConnectionsPermission(String method) {
        refuse();
        assertEquals(403, invoke(method));
        verify(enforcement).signedCallerRefusalWithoutResourcePolicy(anyString(), eq("execute-api:ManageConnections"),
                anyString(), anyMap());
        verifyNoInteractions(connections);
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "DELETE"})
    void missingSignatureDoesNotReachConnections(String method) {
        when(signature.authorize(any(), anyString(), any(), any(), any(), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(ExecuteApiSigV4Authorizer.Failure.MISSING, "missing", null));
        assertEquals(403, invoke(method));
        verifyNoInteractions(connections);
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "DELETE"})
    void exactGrantWorksAndRevocationStopsFurtherAccess(String method) {
        assertEquals("DELETE".equals(method) ? 204 : 200, invoke(method));
        clearInvocations(connections);
        refuse();
        assertEquals(403, invoke(method));
        verifyNoInteractions(connections);
    }

    @Test
    void denialPrecedesOversizePayloadAndMissingConnection() {
        refuse();
        try (Response response = postOverTheLimit("missing")) {
            assertEquals(403, response.getStatus());
            assertEquals("ForbiddenException", response.getHeaderString("x-amzn-ErrorType"));
            assertEquals(new AwsErrorResponse("ForbiddenException", "Forbidden"), response.getEntity());
        }
        verifyNoInteractions(connections);
    }

    @Test
    void allowedGoneConnectionRetainsGoneResponse() {
        when(connections.getConnectionInfo("id")).thenReturn(null);
        assertEquals(410, invoke("GET"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "DELETE"})
    void disabledIamRetainsUnsignedLocalBehavior(String method) {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        when(signature.authorize(any(), anyString(), any(), any(), any(), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(ExecuteApiSigV4Authorizer.Failure.MISSING, "missing", null));
        assertEquals("DELETE".equals(method) ? 204 : 200, invoke(method));
    }

    @ParameterizedTest
    @ValueSource(strings = {"api", "stage", "region"})
    void connectionMustBelongToRequestedApiStageAndRegion(String mismatch) {
        switch (mismatch) {
            case "api" -> info.setApiId("other");
            case "stage" -> info.setStageName("other");
            case "region" -> info.setRegion("us-east-1");
            default -> throw new AssertionError(mismatch);
        }
        assertEquals(410, invoke("POST"));
        verify(connections, never()).sendMessage(anyString(), anyString());
    }

    @Test
    void allowedExistingConnectionRejectsOversizedPayloadWithoutSending() {
        try (Response response = postOverTheLimit("id")) {
            assertEquals(413, response.getStatus());
        }
        verify(connections, never()).sendMessage(anyString(), anyString());
    }

    @Test
    void allowedOversizedPayloadRetainsPrecedenceOverMissingConnection() {
        try (Response response = postOverTheLimit("missing")) {
            assertEquals(413, response.getStatus());
        }
        verifyNoInteractions(connections);
    }

    private Response postOverTheLimit(String connection) {
        return controller.handlePost(headers, uri, "api", "prod", "@connections/" + connection, new byte[131073]);
    }

    private int invoke(String method) {
        byte[] body = "hello".getBytes(StandardCharsets.UTF_8);
        try (Response result = switch (method) {
            case "POST" -> controller.handlePost(headers, uri, "api", "prod", "@connections/id", body);
            case "GET" -> controller.handleGet(headers, uri, "api", "prod", "@connections/id");
            case "DELETE" -> controller.handleDelete(headers, uri, "api", "prod", "@connections/id", new byte[0]);
            default -> throw new AssertionError(method);
        }) {
            return result.getStatus();
        }
    }

    @Override
    Response call() {
        return controller.handlePost(headers, uri, "api", "prod", "@connections/id", new byte[0]);
    }
}
