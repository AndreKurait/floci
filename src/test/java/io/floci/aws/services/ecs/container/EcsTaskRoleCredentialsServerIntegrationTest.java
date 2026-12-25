package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ecs.EcsTaskMetadataController;
import io.floci.aws.services.ecs.EcsTaskMetadataV3Controller;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Exercises the real wire contract end to end: a role minted through the running app's IAM API,
 * a real Vert.x server bound to a free port, and a plain {@link HttpClient} reading the response
 * the way an AWS SDK's {@code ContainerMetadataFetcher} does. Modeled on
 * {@code Ec2InstanceCredentialsIntegrationTest}.
 */
@QuarkusTest
class EcsTaskRoleCredentialsServerIntegrationTest {

    @Inject
    IamService iam;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void credentialsEndpointServesAndRenewsThePublishedPathThenStopsAfterRevoke(boolean expired) throws Exception {
        String account = "356813579012";
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String role = "ecs-task-role-" + suffix;
        String taskArn = "arn:aws:ecs:us-east-1:" + account + ":task/cluster/" + suffix;
        String auth = "AWS4-HMAC-SHA256 Credential=" + account
                + "/20260916/us-east-1/iam/aws4_request, SignedHeaders=host, Signature=abc";
        given().header("Authorization", auth).contentType("application/x-www-form-urlencoded")
                .formParam("Action", "CreateRole").formParam("RoleName", role)
                .formParam("AssumeRolePolicyDocument", "{\"Version\":\"2012-10-17\",\"Statement\":"
                        + "[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"ecs-tasks.amazonaws.com\"},"
                        + "\"Action\":\"sts:AssumeRole\"}]}")
                .post("/").then().statusCode(200);
        String roleArn = "arn:aws:iam::" + account + ":role/" + role;

        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        int port = FreePorts.anyInterfacePort();
        when(config.services().ecs().taskRoleCredentials().port()).thenReturn(port);
        when(config.services().ecs().taskRoleCredentials().ttlSeconds()).thenReturn(21600L);

        Vertx vertx = Vertx.vertx();
        EcsTaskRoleCredentials credentials = spy(new EcsTaskRoleCredentials(iam, config));
        AtomicBoolean workerLookup = new AtomicBoolean();
        doAnswer(invocation -> {
            workerLookup.set(Context.isOnWorkerThread());
            return invocation.callRealMethod();
        }).when(credentials).resolveByPath(anyString(), any(Instant.class));
        EcsTaskRoleCredentialsServer server = new EcsTaskRoleCredentialsServer(vertx, config, credentials);
        String endpoint = "http://127.0.0.1:" + port;
        try (HttpClient client = HttpClient.newHttpClient()) {
            server.start().get(10, TimeUnit.SECONDS);
            Instant issuedAt = Instant.now().minusSeconds(expired ? 21601 : 0);
            String path = credentials.issue(taskArn, roleArn, account, issuedAt).orElseThrow();
            assertTrue(path.matches("^/v2/credentials/[0-9a-f-]{36}$"), path);

            assertEquals(404, get(client, endpoint + "/v2/credentials/" + UUID.randomUUID()).statusCode());

            HttpResponse<String> response = get(client, endpoint + path);
            assertEquals(200, response.statusCode());
            assertEquals(HttpClient.Version.HTTP_1_1, response.version());
            assertTrue(workerLookup.get(), "Credential storage must run on a worker thread");
            JsonObject body = new JsonObject(response.body());
            assertEquals(roleArn, body.getString("RoleArn"));
            assertTrue(Instant.parse(body.getString("Expiration")).isAfter(Instant.now()));
            String key = body.getString("AccessKeyId");
            String token = body.getString("Token");
            assertTrue(key.startsWith("ASIA"));
            assertTrue(iam.findSecretKey(key, token).filter(body.getString("SecretAccessKey")::equals).isPresent());
            assertEquals(account, iam.resolveAccountId(key).orElseThrow());

            credentials.revoke(taskArn);
            assertNotEquals(200, get(client, endpoint + path).statusCode());
            assertTrue(iam.findSecretKey(key, token).isEmpty());
        } finally {
            server.stop();
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            given().header("Authorization", auth).contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DeleteRole").formParam("RoleName", role)
                    .post("/").then().statusCode(200);
        }
    }

    @Test
    void aBindThatFailsLeavesTheNextStartToBindAgain() throws Exception {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        int port = FreePorts.anyInterfacePort();
        when(config.services().ecs().taskRoleCredentials().port()).thenReturn(port);
        Vertx vertx = Vertx.vertx();
        EcsTaskRoleCredentialsServer server =
                new EcsTaskRoleCredentialsServer(vertx, config, mock(EcsTaskRoleCredentials.class));
        try (HttpClient client = HttpClient.newHttpClient()) {
            try (ServerSocket taken = new ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))) {
                ExecutionException refused = assertThrows(ExecutionException.class,
                        () -> server.start().get(10, TimeUnit.SECONDS));
                assertTrue(refused.getCause().getMessage().contains("in use"), refused.getCause().toString());
                assertFalse(server.isRunning(), "a failed bind counts as no server");
                assertTrue(taken.isBound());
            }

            server.start().get(10, TimeUnit.SECONDS);

            assertTrue(server.isRunning());
            assertEquals(404, get(client, "http://127.0.0.1:" + port + "/v2/credentials/" + UUID.randomUUID())
                    .statusCode());
        } finally {
            server.stop();
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    /**
     * The task metadata paths answer on the credentials server too, which is what 169.254.170.2 forwards to: a
     * VPC-routed task reaches that address when Floci's own port is not routed for it.
     */
    @Test
    @SuppressWarnings("unchecked")
    void servesTheTaskMetadataPathsTheEndpointAddressForwards() throws Exception {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        int port = FreePorts.anyInterfacePort();
        when(config.services().ecs().taskRoleCredentials().port()).thenReturn(port);
        EcsTaskMetadataController v4 = mock(EcsTaskMetadataController.class);
        EcsTaskMetadataV3Controller v3 = mock(EcsTaskMetadataV3Controller.class);
        ObjectNode task = JacksonConfig.jsonMapper().createObjectNode()
                .put("Cluster", "arn:aws:ecs:us-east-1:000000000000:cluster/c")
                .put("TaskARN", "arn:aws:ecs:us-east-1:000000000000:task/c/t");
        when(v4.task("known")).thenReturn(Response.ok(task).build());
        when(v3.task("known")).thenReturn(Response.ok(task).build());
        when(v4.container("missing")).thenReturn(Response.status(404)
                .entity(JacksonConfig.jsonMapper().createObjectNode().put("error", "none")).build());
        Instance<EcsTaskMetadataController> v4Instance = mock(Instance.class);
        Instance<EcsTaskMetadataV3Controller> v3Instance = mock(Instance.class);
        when(v4Instance.isResolvable()).thenReturn(true);
        when(v4Instance.get()).thenReturn(v4);
        when(v3Instance.isResolvable()).thenReturn(true);
        when(v3Instance.get()).thenReturn(v3);
        Vertx vertx = Vertx.vertx();
        EcsTaskRoleCredentialsServer server = new EcsTaskRoleCredentialsServer(vertx, config,
                mock(EcsTaskRoleCredentials.class), v4Instance, v3Instance);
        try (HttpClient client = HttpClient.newHttpClient()) {
            server.start().get(10, TimeUnit.SECONDS);
            String base = "http://127.0.0.1:" + port;
            for (String path : List.of("/v4/known/task", "/v3/known/task")) {
                HttpResponse<String> response = get(client, base + path);
                assertEquals(200, response.statusCode(), path);
                assertTrue(response.headers().firstValue("content-type").orElse("").startsWith("application/json"));
                JsonNode body = JacksonConfig.jsonMapper().readTree(response.body());
                assertEquals("arn:aws:ecs:us-east-1:000000000000:task/c/t", body.get("TaskARN").asString(), path);
            }
            HttpResponse<String> missing = get(client, base + "/v4/missing");
            assertEquals(404, missing.statusCode());
            assertTrue(missing.body().contains("\"error\""), missing.body());
        } finally {
            server.stop();
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    private static HttpResponse<String> get(HttpClient client, String url) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
