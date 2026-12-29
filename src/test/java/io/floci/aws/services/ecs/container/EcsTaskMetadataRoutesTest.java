package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.services.ecs.EcsTaskMetadataController;
import io.floci.aws.services.ecs.EcsTaskMetadataV2;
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
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The ECS task metadata v3 and v4 endpoints are served on the task-role credentials port, beside the credentials, so
 * one proxy on a task's network reaches both. Version 2 is served on the proxies' own port, to them alone.
 */
@ResourceLock(ParallelLocks.PORTS)
class EcsTaskMetadataRoutesTest {

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final EcsTaskMetadataController v4 = mock(EcsTaskMetadataController.class);
    private final EcsTaskMetadataV3Controller v3 = mock(EcsTaskMetadataV3Controller.class);
    private final Vertx vertx = Vertx.vertx();
    /** The addresses this test connects from: a proxy's, and a container's that is none. */
    private static final String PROXY = "127.0.0.2";
    private static final String STRANGER = "127.0.0.3";
    private final EcsTaskMetadataV2 v2 = mock(EcsTaskMetadataV2.class);
    private EcsTaskRoleCredentialsServer server;
    private int port;
    private int proxiedPort;

    @BeforeEach
    void config() throws IOException {
        int[] ports = FreePorts.anyInterfacePorts(2);
        port = ports[0];
        when(config.services().ecs().taskRoleCredentials().port()).thenReturn(port);
        proxiedPort = ports[1];
        when(config.services().ecs().taskRoleCredentials().proxiedPort()).thenReturn(proxiedPort);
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

    @Test
    void theProxiesPortServesVersion2ForTheClientAProxyNames() throws Exception {
        when(v2.task("172.18.0.9")).thenReturn(Response.ok(Map.of("Family", "orders")).build());
        when(v2.taskWithTags("172.18.0.9")).thenReturn(Response.ok(Map.of("Family", "tagged")).build());
        when(v2.container("172.18.0.9", "docker-1")).thenReturn(Response.ok(Map.of("Name", "web")).build());
        when(v2.taskStats("172.18.0.9")).thenReturn(Response.ok(Map.of("docker-1", Map.of())).build());
        when(v2.containerStats("172.18.0.9", "docker-1")).thenReturn(Response.ok(Map.of("read", "now")).build());
        when(v2.task("172.18.0.4")).thenReturn(Response.status(400).entity("no task").build());
        startWithProxies();

        assertEquals("200 {\"Family\":\"orders\"}", proxied(PROXY, "172.18.0.9", "/v2/metadata"));
        assertEquals("200 {\"Family\":\"orders\"}", proxied(PROXY, "172.18.0.9", "/v2/metadata/"));
        assertEquals("200 {\"Family\":\"tagged\"}", proxied(PROXY, "172.18.0.9", "/v2/metadata/taskWithTags"));
        assertEquals("200 {\"Family\":\"tagged\"}", proxied(PROXY, "172.18.0.9", "/v2/metadataWithTags"));
        assertEquals("200 {\"Name\":\"web\"}", proxied(PROXY, "172.18.0.9", "/v2/metadata/docker-1"));
        assertEquals("200 {\"docker-1\":{}}", proxied(PROXY, "172.18.0.9", "/v2/stats"));
        assertEquals("200 {\"read\":\"now\"}", proxied(PROXY, "172.18.0.9", "/v2/stats/docker-1"));
        assertEquals("400 \"no task\"", proxied(PROXY, "172.18.0.4", "/v2/metadata"));
        assertEquals("204", proxied(PROXY, "169.254.170.2", "/floci/this").strip());
        assertEquals("404", get("/floci/this").substring(0, 3), "only the port for the proxies answers it");
    }

    @Test
    void whatIsNoProxyGetsNoAnswerFromVersion2WhoeverItNames() throws Exception {
        when(v4.task("abc")).thenReturn(Response.ok(Map.of("Family", "orders")).build());
        startWithProxies();

        assertEquals("", proxied(STRANGER, "172.18.0.9", "/v2/metadata"), "a container may name any client");
        assertEquals("", proxied(PROXY, null, "/v2/metadata"), "no preface, no client");
        assertEquals("404", get("/v2/metadata").substring(0, 3), "the first port knows the proxy alone");
        verify(v2, never()).task(any());
        // Version 4 asks by the path alone, so it is served to all that the first port serves.
        assertEquals("200 {\"Family\":\"orders\"}", proxied(STRANGER, "172.18.0.9", "/v4/abc/task"));
    }

    private void start(Instance<EcsTaskMetadataController> metadataV4,
                       Instance<EcsTaskMetadataV3Controller> metadataV3) throws Exception {
        server = server(metadataV4, metadataV3, null);
        server.start().get(10, TimeUnit.SECONDS);
    }

    private EcsTaskRoleCredentialsServer server(Instance<EcsTaskMetadataController> metadataV4,
                                                Instance<EcsTaskMetadataV3Controller> metadataV3,
                                                HostListenerAddresses hostListeners) {
        ContainerDetector detector = mock(ContainerDetector.class);
        DockerBridgeAddress bridge = mock(DockerBridgeAddress.class);
        when(bridge.resolve()).thenReturn(Optional.empty());
        return new EcsTaskRoleCredentialsServer(vertx, config, mock(EcsTaskRoleCredentials.class), metadataV4,
                metadataV3, new EcsTaskRoleCredentialsBindAddresses(config, () -> "127.0.0.1", detector, bridge,
                        mock(CurrentContainerNetworkResolver.class), address -> false), hostListeners, null);
    }

    /** As in CDI, with a Docker that tells the container at each of this test's addresses. */
    private void startWithProxies() throws Exception {
        Map<String, String> containers = Map.of(PROXY, "proxy-1", STRANGER, "stranger");
        HostListenerAddresses docker = new HostListenerAddresses(config, () -> "127.0.0.1", mock(ContainerDetector.class),
                mock(DockerBridgeAddress.class), address -> false) {
            @Override
            public ConnectionAdmission forContainers(Predicate<String> container) {
                return new ConnectionAdmission() {
                    @Override
                    public Verdict verdict(InetAddress local, InetAddress peer) {
                        return Verdict.READ_DOCKER;
                    }

                    @Override
                    public boolean admits(InetAddress local, InetAddress peer) {
                        return container.test(containers.get(peer.getHostAddress()));
                    }
                };
            }
        };
        server = server(resolvable(v4), resolvable(v3), docker);
        server.metadataV2 = resolvable(v2);
        server.proxy = mock(EcsCredentialsProxy.class);
        when(server.proxy.isProxy("proxy-1")).thenReturn(true);
        when(server.proxy.probePath()).thenReturn("/floci/this");
        server.start().get(10, TimeUnit.SECONDS);
    }

    /**
     * The answer to a request on the proxies' port from {@code source}, behind a preface that names {@code client},
     * or none when it is null; empty when the connection is closed without one.
     */
    private String proxied(String source, String client, String path) throws IOException {
        try (Socket socket = new Socket(InetAddress.getByName("127.0.0.1"), proxiedPort,
                InetAddress.getByName(source), 0)) {
            socket.setSoTimeout(5_000);
            String preface = client == null ? "" : "PROXY TCP4 " + client + " 172.18.0.3 40000 80\r\n";
            socket.getOutputStream().write((preface + "GET " + path + " HTTP/1.1\r\nHost: 169.254.170.2\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            String answer = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return answer.isEmpty() ? "" : answer.substring(9, 12) + " " + answer.split("\r\n\r\n", 2)[1];
        } catch (SocketException reset) {
            return "";
        }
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
