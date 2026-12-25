package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsErrorResponse;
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
import java.time.Clock;
import java.util.List;
import java.util.Optional;

import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * What a call to the {@code @connections} API keeps around its one IAM decision: the decision is for
 * {@code execute-api:ManageConnections}, a refusal is a 403 {@code ForbiddenException} that precedes the payload limit
 * and the connection lookup, an allowed call over 128 KB is a 413, and a connection of another API, stage or Region is
 * answered as gone.
 */
class ManageConnectionsRetainedContractTest {
    private static final String OWNER = "111122223333";
    private static final String USER = "arn:aws:iam::" + OWNER + ":user/caller";
    private EmulatorConfig config;
    private ExecuteApiSigV4Authorizer signature;
    private IamEnforcementFilter enforcement;
    private WebSocketConnectionManager connections;
    private ApiGatewayExecuteController controller;
    private UriInfo uri;
    private HttpHeaders headers;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(ignored -> List.<ResourcePolicyProvider>of().iterator());
        Instance<ScpProvider> scpInstance = mock(Instance.class);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        CallerCallAuthorizer callers = new CallerCallAuthorizer(config, mock(IamService.class),
                new IamPolicyEvaluator(mapper), providers, scpInstance);
        signature = mock(ExecuteApiSigV4Authorizer.class);
        when(signature.authorize(any(), anyString(), any(), any(), any(), any())).thenReturn(
                new ExecuteApiSigV4Authorizer.Result(null, null,
                        new ExecuteApiSigV4Authorizer.CallerIdentity("key", OWNER, USER, "id"),
                        "key/20261221/us-west-2/execute-api/aws4_request"));
        ApiGatewayV2Service gateway = mock(ApiGatewayV2Service.class);
        when(gateway.hasWebSocketApi("api")).thenReturn(true);
        when(gateway.findApiOwner("api")).thenReturn(Optional.of(new ApiGatewayV2Service.ApiOwner(OWNER, "us-west-2")));
        connections = mock(WebSocketConnectionManager.class);
        when(connections.getConnectionInfo("connection")).thenReturn(
                new ConnectionInfo("connection", "api", "prod", "us-west-2", 1, 2, "127.0.0.1", "test"));
        enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenAnswer(invocation -> config.services().iam().enforcementEnabled());
        headers = mock(HttpHeaders.class);
        uri = mock(UriInfo.class);
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/api/prod/@connections/connection"));
        controller = new ApiGatewayExecuteController(null, null, gateway, null,
                new RegionResolver("us-east-1", "999999999999"), mapper, null, null, connections,
                null, null, new ApiGatewayExecuteRouteContext(), null, new RequestContext(), signature,
                null, null, null, null, callers, null, null, Clock.systemUTC(),
                allowing(ApiGatewayIntegrationAuthorizer.class),
                new ExecuteApiResourcePolicy(enforcement, mock(ApiGatewayService.class)));
    }

    private void refuse() {
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Optional.of(new CallerRefusal(USER,
                        "because no identity-based policy allows the execute-api:ManageConnections action", "no")));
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
        try (Response response = controller.handlePost(headers, uri, "api", "prod", "@connections/missing", new byte[131073])) {
            assertEquals(403, response.getStatus());
            assertEquals("ForbiddenException", response.getHeaderString("x-amzn-ErrorType"));
            assertEquals(new AwsErrorResponse("ForbiddenException", "Forbidden"), response.getEntity());
        }
        verifyNoInteractions(connections);
    }

    @Test
    void allowedGoneConnectionRetainsGoneResponse() {
        when(connections.getConnectionInfo("connection")).thenReturn(null);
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
        ConnectionInfo info = new ConnectionInfo("connection", "api", "prod", "us-west-2", 1, 2, null, null);
        switch (mismatch) {
            case "api" -> info.setApiId("other");
            case "stage" -> info.setStageName("other");
            case "region" -> info.setRegion("us-east-1");
            default -> throw new AssertionError(mismatch);
        }
        when(connections.getConnectionInfo("connection")).thenReturn(info);
        assertEquals(410, invoke("POST"));
        verify(connections, never()).sendMessage(anyString(), anyString());
    }

    @Test
    void allowedExistingConnectionRejectsOversizedPayloadWithoutSending() {
        try (Response response = controller.handlePost(headers, uri, "api", "prod", "@connections/connection", new byte[131073])) {
            assertEquals(413, response.getStatus());
        }
        verify(connections, never()).sendMessage(anyString(), anyString());
    }

    @Test
    void allowedOversizedPayloadRetainsPrecedenceOverMissingConnection() {
        try (Response response = controller.handlePost(headers, uri, "api", "prod", "@connections/missing", new byte[131073])) {
            assertEquals(413, response.getStatus());
        }
        verifyNoInteractions(connections);
    }

    private int invoke(String method) {
        try (Response response = switch (method) {
            case "GET" -> controller.handleGet(headers, uri, "api", "prod", "@connections/connection");
            case "POST" -> controller.handlePost(headers, uri, "api", "prod", "@connections/connection", new byte[0]);
            case "DELETE" -> controller.handleDelete(headers, uri, "api", "prod", "@connections/connection", new byte[0]);
            default -> throw new AssertionError(method);
        }) {
            return response.getStatus();
        }
    }
}
