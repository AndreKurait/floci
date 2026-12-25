package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamEnforcementFilter.CallerRefusal;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.websocket.ConnectionInfo;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketConnectionManager;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ScpProvider;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * A call to a WebSocket API's {@code @connections} API is decided once, by
 * {@link ExecuteApiResourcePolicy#connectionsRefusal}: {@code execute-api:ManageConnections} on the call's ARN, which
 * names the connection, in the API owner's partition, Region and account. A refused call never reads or changes a
 * connection, and a connection of another API, stage or Region is answered as gone.
 */
class ManageConnectionsIamTest {
    private static final String OWNER = "111122223333";
    private static final String USER = "arn:aws:iam::" + OWNER + ":user/caller";
    private static final String VERIFIED = "AWS4-HMAC-SHA256 Credential=key/20261221/us-west-2/execute-api/aws4_request";
    private EmulatorConfig config;
    private ExecuteApiSigV4Authorizer signature;
    private IamEnforcementFilter enforcement;
    private WebSocketConnectionManager connections;
    private ApiGatewayExecuteController controller;
    private ApiGatewayV2Service gateway;
    private ApiGatewayExecuteRouteContext routeContext;
    private HttpHeaders headers;
    private UriInfo uri;
    private ConnectionInfo info;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        Instance<ScpProvider> scp = mock(Instance.class);
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.<ResourcePolicyProvider>of().iterator());
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        CallerCallAuthorizer callers = new CallerCallAuthorizer(config, mock(IamService.class),
                new IamPolicyEvaluator(mapper), providers, scp);
        gateway = mock(ApiGatewayV2Service.class);
        when(gateway.hasWebSocketApi("api")).thenReturn(true);
        when(gateway.findApiOwner("api")).thenReturn(Optional.of(new ApiGatewayV2Service.ApiOwner(OWNER, "us-west-2")));
        connections = mock(WebSocketConnectionManager.class);
        info = new ConnectionInfo("id", "api", "prod", "us-west-2", 0, 0, "127.0.0.1", "test");
        when(connections.getConnectionInfo("id")).thenReturn(info);
        signature = mock(ExecuteApiSigV4Authorizer.class);
        when(signature.authorize(any(), anyString(), any(), any(), any(), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(null, null,
                        new ExecuteApiSigV4Authorizer.CallerIdentity("key", OWNER, USER, "caller"),
                        "key/20261221/us-west-2/execute-api/aws4_request"));
        enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenAnswer(invocation -> config.services().iam().enforcementEnabled());
        headers = mock(HttpHeaders.class);
        uri = mock(UriInfo.class);
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/prod/@connections/id"));
        routeContext = new ApiGatewayExecuteRouteContext();
        controller = new ApiGatewayExecuteController(null, null, gateway, null,
                new RegionResolver("us-east-1", "999999999999"), mapper, null, null, connections, null, null,
                routeContext, null, new RequestContext(), signature, null, null, null, null, callers,
                null, null, Clock.systemUTC(), allowing(ApiGatewayIntegrationAuthorizer.class),
                new ExecuteApiResourcePolicy(enforcement, mock(ApiGatewayService.class)));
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

    private int invoke(String method) {
        try (Response result = switch (method) {
            case "POST" -> controller.handlePost(headers, uri, "api", "prod", "@connections/id", "hello".getBytes(StandardCharsets.UTF_8));
            case "GET" -> controller.handleGet(headers, uri, "api", "prod", "@connections/id");
            case "DELETE" -> controller.handleDelete(headers, uri, "api", "prod", "@connections/id", new byte[0]);
            default -> throw new AssertionError(method);
        }) {
            return result.getStatus();
        }
    }
}
