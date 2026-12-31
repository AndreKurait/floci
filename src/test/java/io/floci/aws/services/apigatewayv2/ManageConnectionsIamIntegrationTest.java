package io.floci.aws.services.apigatewayv2;

import io.floci.aws.services.apigatewayv2.websocket.ConnectionInfo;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketConnectionManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.specification.RequestSpecification;
import io.vertx.core.http.ServerWebSocket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewaymanagementapi.ApiGatewayManagementApiClient;
import software.amazon.awssdk.services.apigatewaymanagementapi.model.ApiGatewayManagementApiException;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** Who may read, write to and close a WebSocket API's connections, through the SDK and by requests signed here. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class ManageConnectionsIamIntegrationTest {

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();
    @InjectSpy
    WebSocketConnectionManager connections;
    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void sdkGetPostDeleteRequireGrantAndRecheckRevocation() {
        Connection c = connection();
        AccessKey user = account.user(IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        ApiGatewayManagementApiClient client = client(c, basic(user));
        assertStatus(403, () -> client.getConnection(b -> b.connectionId(c.id())));
        assertStatus(403, () -> post(client, c.id(), "denied"));
        assertStatus(403, () -> client.deleteConnection(b -> b.connectionId(c.id())));
        assertFalse(connections.isServerInitiatedClose(c.id()));
        verifyNoInteractions(c.socket());
        account.setPolicy(user, c.policy("*").replace("ManageConnections", "Invoke"));
        assertStatus(403, () -> client.getConnection(b -> b.connectionId(c.id())));
        account.setPolicy(user, c.policy("*"));
        assertNotNull(client.getConnection(b -> b.connectionId(c.id())).connectedAt());
        post(client, c.id(), "allowed");
        verify(c.socket()).writeTextMessage("allowed");
        account.setPolicy(user, IamTestPolicies.deny(c.policy("*")));
        assertStatus(403, () -> client.deleteConnection(b -> b.connectionId(c.id())));
        assertFalse(connections.isServerInitiatedClose(c.id()));
        account.setPolicy(user, c.policy("*"));
        client.deleteConnection(b -> b.connectionId(c.id()));
        assertTrue(connections.isServerInitiatedClose(c.id()));
        verify(c.socket()).close();
    }

    @Test
    void unsignedMalformedAndIncorrectMethodGrantsCannotReadMetadata() {
        Connection c = connection();
        given().get(c.path()).then().statusCode(403);
        given().header("Authorization", "AWS4-HMAC-SHA256 invalid").get(c.path()).then().statusCode(403);
        AccessKey user = account.user(c.policy("POST"));
        ApiGatewayManagementApiClient client = client(c, basic(user));
        assertStatus(403, () -> client.getConnection(b -> b.connectionId(c.id())));
        account.setPolicy(user, c.policy("*").replace("/prod/", "/other/"));
        assertStatus(403, () -> client.deleteConnection(b -> b.connectionId(c.id())));
        assertFalse(connections.isServerInitiatedClose(c.id()));
        verifyNoInteractions(c.socket());
    }

    @Test
    void issuedStsSessionUsesFullRolePathSessionPolicyTokenAndCurrentRoleGrant() {
        Connection c = connection();
        Role role = role(c.policy("*"));
        AwsSessionCredentials allowed = assume(role, null);
        for (AwsCredentials refused : List.of(assume(role, IamTestPolicies.deny(c.policy("*"))),
                AwsBasicCredentials.create(allowed.accessKeyId(), allowed.secretAccessKey()),
                AwsSessionCredentials.create(allowed.accessKeyId(), allowed.secretAccessKey(), "wrong"))) {
            ApiGatewayManagementApiClient client = client(c, refused);
            assertStatus(403, () -> client.getConnection(b -> b.connectionId(c.id())));
        }
        ApiGatewayManagementApiClient valid = client(c, allowed);
        assertNotNull(valid.getConnection(b -> b.connectionId(c.id())).identity());
        account.setPolicy(role, IamTestPolicies.deny(c.policy("*")));
        assertStatus(403, () -> valid.deleteConnection(b -> b.connectionId(c.id())));
        assertFalse(connections.isServerInitiatedClose(c.id()));
    }

    @Test
    void connectionFromDifferentApiIsNotReachableThroughPermittedApi() {
        Connection permitted = connection();
        Connection other = connection();
        ApiGatewayManagementApiClient client = client(permitted, basic(account.user(permitted.policy("*"))));
        assertStatus(410, () -> post(client, other.id(), "wrong-api"));
        verifyNoInteractions(other.socket());
    }

    @Test
    void presignedManagementRequestStillRequiresCurrentGrant() throws Exception {
        Connection c = connection();
        AccessKey user = account.user(c.policy("*"));
        String query = ExecuteApiRequestSigner.presignedQueryString("GET", c.path(), host(), user.accessKeyId(),
                user.secretAccessKey(), "us-east-1", Instant.now(), 60);
        given().urlEncodingEnabled(false).get(c.path() + "?" + query).then().statusCode(200);
        account.setPolicy(user, IamTestPolicies.deny(c.policy("*")));
        given().urlEncodingEnabled(false).get(c.path() + "?" + query).then().statusCode(403);
    }

    /** In the default account, in which Floci looks for the API that a client opens a socket to. */
    @Test
    void actualSocketReceivesOnlyAuthorizedMessagesAndAuthorizedClose() throws Exception {
        ApiGatewayV2Client apis = AwsTestClients.create(ApiGatewayV2Client.builder(), "test", Region.US_EAST_1);
        cleanup.register(apis::close);
        Connection c = connection("000000000000", apis);
        cleanup.register(() -> apis.deleteApi(b -> b.apiId(c.api())));
        CompletableFuture<String> registered = new CompletableFuture<>();
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            ConnectionInfo info = invocation.getArgument(1);
            if (c.api().equals(info.getApiId())) {
                registered.complete(invocation.getArgument(0));
            }
            return result;
        }).when(connections).register(anyString(), any());
        CompletableFuture<String> message = new CompletableFuture<>();
        CompletableFuture<Integer> closed = new CompletableFuture<>();
        try (HttpClient http = HttpClient.newHttpClient();
                SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "socket-", "test", c.policy("*"))) {
            ApiGatewayManagementApiClient client = client(c,
                    AwsBasicCredentials.create(user.accessKeyId(), user.secretAccessKey()));
            WebSocket socket = http.newWebSocketBuilder().buildAsync(
                    URI.create("ws://" + host() + "/ws/" + c.api() + "/prod"), new WebSocket.Listener() {
                        @Override
                        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                            message.complete(data.toString());
                            webSocket.request(1);
                            return null;
                        }

                        @Override
                        public CompletionStage<?> onClose(WebSocket webSocket, int status, String reason) {
                            closed.complete(status);
                            return null;
                        }
                    }).get(10, TimeUnit.SECONDS);
            try {
                String id = registered.get(10, TimeUnit.SECONDS);
                assertNotNull(client.getConnection(b -> b.connectionId(id)).identity());
                // Registered before the client has the 101; the server attaches the socket just after it.
                await("socket attached").atMost(Duration.ofSeconds(10)).until(() -> connections.isConnected(id));
                setPolicy(user, IamTestPolicies.deny(c.policy("*")));
                assertStatus(403, () -> post(client, id, "denied"));
                assertStatus(403, () -> client.deleteConnection(b -> b.connectionId(id)));
                assertTrue(connections.isConnected(id));
                assertFalse(closed.isDone());
                setPolicy(user, c.policy("*"));
                post(client, id, "allowed");
                assertEquals("allowed", message.get(10, TimeUnit.SECONDS));
                client.deleteConnection(b -> b.connectionId(id));
                closed.get(10, TimeUnit.SECONDS);
            } finally {
                socket.abort();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "DELETE"})
    void signedCallerNeedsMethodGrantAndRevocationStopsSocketAccess(String method) throws Exception {
        Connection c = connection();
        AccessKey user = account.user(IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        assertEquals(403, send(c.path(), method, basic(user)));
        account.setPolicy(user, c.policy(method).replace("ManageConnections", "Invoke"));
        assertEquals(403, send(c.path(), method, basic(user)));
        verifyNoInteractions(c.socket());
        account.setPolicy(user, c.policy(method));
        assertEquals("DELETE".equals(method) ? 204 : 200, send(c.path(), method, basic(user)));
        if ("POST".equals(method)) {
            verify(c.socket()).writeTextMessage("hello");
        } else if ("DELETE".equals(method)) {
            verify(c.socket()).close();
        }
        clearInvocations(c.socket());
        account.setPolicy(user, IamTestPolicies.deny(c.policy(method)));
        assertEquals(403, send(c.path(), method, basic(user)));
        verifyNoInteractions(c.socket());
    }

    @Test
    void unsignedOrTamperedRequestCannotUseConnection() throws Exception {
        Connection c = connection();
        given().body("hello").post(c.path()).then().statusCode(403);
        AwsCredentials user = basic(account.user(c.policy("*")));
        given().headers(signed(c.path(), "POST", user)).body("changed").post(c.path()).then().statusCode(403);
        verifyNoInteractions(c.socket());
        assertEquals(200, send(c.path(), "POST", user));
    }

    @Test
    void issuedSessionPolicyAndTokenAreEnforced() throws Exception {
        Connection c = connection();
        Role role = role(c.policy("POST"));
        assertEquals(403, send(c.path(), "POST", assume(role, IamTestPolicies.deny(c.policy("POST")))));
        AwsSessionCredentials allowed = assume(role, null);
        assertEquals(403, send(c.path(), "POST",
                AwsBasicCredentials.create(allowed.accessKeyId(), allowed.secretAccessKey())));
        assertEquals(403, send(c.path(), "POST",
                AwsSessionCredentials.create(allowed.accessKeyId(), allowed.secretAccessKey(), "wrong-token")));
        verifyNoInteractions(c.socket());
        assertEquals(200, send(c.path(), "POST", allowed));
        verify(c.socket()).writeTextMessage("hello");
    }

    @Test
    void virtualHostRewriteRetainsSignedPathAndApiOwner() throws Exception {
        Connection c = connection();
        AccessKey user = account.user(c.policy("*"));
        String host = c.api() + ".execute-api.us-east-1.amazonaws.com";
        String path = "/prod/@connections/" + c.id();
        given().headers(ExecuteApiRequestSigner.signedHeaders("POST", path.replace("@", "%40"), Map.of(), host,
                        "hello".getBytes(StandardCharsets.UTF_8), user.accessKeyId(), user.secretAccessKey(),
                        "us-east-1", Instant.now()))
                .header("Host", host).body("hello").post(path).then().statusCode(200);
        verify(c.socket()).writeTextMessage("hello");
    }

    @Test
    void connectionCannotBeRetargetedThroughAnotherApiOrStage() throws Exception {
        Connection first = connection();
        Connection second = connection();
        AwsCredentials user = basic(account.user(IamTestPolicies.allow("\"execute-api:ManageConnections\"", "*")));
        assertEquals(410, send(first.path().replace(first.api(), second.api()), "POST", user));
        assertEquals(410, send(first.path().replace("/prod/", "/other/"), "POST", user));
        verifyNoInteractions(first.socket(), second.socket());
    }

    private void setPolicy(SignedIamUsers.User user, String policy) throws Exception {
        SignedIamUsers.iam(endpoint, "PutUserPolicy", Map.of("UserName", user.name(), "PolicyName", "test",
                "PolicyDocument", policy)).then().statusCode(200);
    }

    private Connection connection() {
        return connection(account.id(), account.client(ApiGatewayV2Client.builder()));
    }

    /** A connection of the stage prod of a new API of {@code owner}, whose other end is a mock. */
    private Connection connection(String owner, ApiGatewayV2Client apis) {
        String api = apis.createApi(b -> b.name("connections").protocolType("WEBSOCKET")
                .routeSelectionExpression("$request.body.action")).apiId();
        apis.createStage(b -> b.apiId(api).stageName("prod"));
        String id = UUID.randomUUID().toString();
        ServerWebSocket socket = mock(ServerWebSocket.class);
        cleanup.register(() -> connections.unregister(id));
        connections.register(id,
                new ConnectionInfo(id, api, "prod", "us-east-1", 1, 2, "127.0.0.1", "fixture"), socket);
        return new Connection(owner, api, id, socket);
    }

    private record Connection(String account, String api, String id, ServerWebSocket socket) {
        String path() {
            return "/execute-api/" + api + "/prod/@connections/" + id;
        }

        /** Allows {@code method} on every connection of the stage. */
        String policy(String method) {
            return IamTestPolicies.allow("\"execute-api:ManageConnections\"",
                    "arn:aws:execute-api:us-east-1:" + account + ":" + api + "/prod/" + method + "/@connections/*");
        }
    }

    private ApiGatewayManagementApiClient client(Connection c, AwsCredentials credentials) {
        ApiGatewayManagementApiClient client = AwsTestClients.create(ApiGatewayManagementApiClient.builder(),
                credentials, Region.US_EAST_1, endpoint.resolve("execute-api/" + c.api() + "/prod"));
        cleanup.register(client::close);
        return client;
    }

    private static void post(ApiGatewayManagementApiClient client, String id, String data) {
        client.postToConnection(b -> b.connectionId(id).data(SdkBytes.fromUtf8String(data)));
    }

    private Role role(String policy) {
        return account.role(IamTestPolicies.trust(account.id(), "\"sts:AssumeRole\""), policy);
    }

    private AwsSessionCredentials assume(Role role, String policy) {
        Credentials issued = account.client(StsClient.builder()).assumeRole(b -> b.roleArn(role.arn())
                .roleSessionName("manage-session").policy(policy)).credentials();
        return AwsSessionCredentials.create(issued.accessKeyId(), issued.secretAccessKey(), issued.sessionToken());
    }

    private static AwsCredentials basic(AccessKey user) {
        return AwsBasicCredentials.create(user.accessKeyId(), user.secretAccessKey());
    }

    private String host() {
        return endpoint.getHost() + ":" + endpoint.getPort();
    }

    private Map<String, String> signed(String path, String method, AwsCredentials caller) throws Exception {
        byte[] body = ("POST".equals(method) ? "hello" : "").getBytes(StandardCharsets.UTF_8);
        return ExecuteApiRequestSigner.signedHeaders(method, path.replace("@", "%40"), Map.of(), host(), body,
                caller.accessKeyId(), caller.secretAccessKey(), "us-east-1", Instant.now());
    }

    /** The status of a request to {@code path} that {@code caller} signed. A POST sends hello. */
    private int send(String path, String method, AwsCredentials caller) throws Exception {
        RequestSpecification request = given().headers(signed(path, method, caller));
        if (caller instanceof AwsSessionCredentials session) {
            request.header("X-Amz-Security-Token", session.sessionToken());
        }
        if ("POST".equals(method)) {
            request.body("hello");
        }
        return request.request(method, path).statusCode();
    }

    private static void assertStatus(int status, Executable call) {
        assertEquals(status, assertThrows(ApiGatewayManagementApiException.class, call).statusCode());
    }
}
