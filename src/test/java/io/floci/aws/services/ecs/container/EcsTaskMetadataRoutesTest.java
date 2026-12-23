package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.services.ecs.EcsTaskMetadataController;
import io.floci.aws.services.ecs.EcsTaskMetadataV3Controller;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.floci.core.docker.ContainerDetector;
import io.vertx.core.Vertx;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The ECS task metadata v3 and v4 endpoints are served on the task-role credentials port, beside the credentials, so
 * one proxy on a task's network reaches both.
 */
@ResourceLock(ParallelLocks.PORTS)
class EcsTaskMetadataRoutesTest {

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final EcsTaskMetadataController v4 = mock(EcsTaskMetadataController.class);
    private final EcsTaskMetadataV3Controller v3 = mock(EcsTaskMetadataV3Controller.class);
    private final Vertx vertx = Vertx.vertx();
    private EcsTaskRoleCredentialsServer server;
    private int port;

    @BeforeEach
    void config() throws IOException {
        port = FreePorts.anyInterfacePort();
        when(config.services().ecs().taskRoleCredentials().port()).thenReturn(port);
        when(config.services().ecs().taskRoleCredentials().host()).thenReturn(Optional.empty());
    }

    @AfterEach
    void close() throws Exception {
        if (server != null) {
            server.stop();
        }
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void theCredentialsPortServesTheTaskMetadataOfBothVersions() throws Exception {
        when(v4.container("abc")).thenReturn(Response.ok(Map.of("Name", "web")).build());
        when(v4.task("abc")).thenReturn(Response.ok(Map.of("Family", "orders")).build());
        when(v3.task("abc")).thenReturn(Response.ok(Map.of("Family", "orders-v3")).build());
        when(v3.container("gone")).thenReturn(Response.status(404).build());
        start(resolvable(v4), resolvable(v3));

        assertEquals("200 {\"Name\":\"web\"}", get("/v4/abc"));
        assertEquals("200 {\"Family\":\"orders\"}", get("/v4/abc/task"));
        assertEquals("200 {\"Family\":\"orders-v3\"}", get("/v3/abc/task"));
        assertEquals("404 ", get("/v3/gone"));
    }

    /** Built without the metadata controllers, as upstream's server is, the port serves the credentials alone. */
    @Test
    void withoutTheMetadataControllersThePortServesNoMetadata() throws Exception {
        start(null, null);

        assertEquals("404 ", get("/v4/abc").substring(0, 4));
    }

    private void start(Instance<EcsTaskMetadataController> metadataV4,
                       Instance<EcsTaskMetadataV3Controller> metadataV3) throws Exception {
        ContainerDetector detector = mock(ContainerDetector.class);
        DockerBridgeAddress bridge = mock(DockerBridgeAddress.class);
        when(bridge.resolve()).thenReturn(Optional.empty());
        server = new EcsTaskRoleCredentialsServer(vertx, config, mock(EcsTaskRoleCredentials.class), metadataV4,
                metadataV3, new EcsTaskRoleCredentialsBindAddresses(config, () -> "127.0.0.1", detector, bridge,
                        mock(CurrentContainerNetworkResolver.class), address -> false), null, null);
        server.start().get(10, TimeUnit.SECONDS);
    }

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> resolvable(T controller) {
        Instance<T> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(controller);
        return instance;
    }

    private String get(String path) throws IOException, InterruptedException {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            return response.statusCode() + " " + response.body();
        }
    }
}
