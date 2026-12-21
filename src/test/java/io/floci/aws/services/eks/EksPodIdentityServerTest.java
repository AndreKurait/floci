package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.common.docker.DockerNetworkSubnets;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.services.eks.model.EksPodIdentityCredentialsResponse;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.floci.core.docker.ContainerDetector;
import io.vertx.core.Vertx;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.Answers;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Each node's {@code 169.254.170.23:80} is forwarded to this server, which answers only the Pod Identity credentials,
 * as the agent does on EKS: never Floci's API.
 */
@ResourceLock(ParallelLocks.PORTS)
class EksPodIdentityServerTest {

    private final EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
    private final List<String> exchanged = new ArrayList<>();
    private Vertx vertx;
    private int port;
    private EksPodIdentityServer server;
    private Function<String, Response> exchange = header -> {
        exchanged.add(header);
        return Response.ok(new EksPodIdentityCredentialsResponse("ASIAEXAMPLE", "secret", "token", "123456789012",
                "2030-01-01T00:00:00Z"), MediaType.APPLICATION_JSON).build();
    };

    @BeforeEach
    void setUp() throws IOException {
        vertx = Vertx.vertx();
        port = FreePorts.anyInterfacePort();
        when(config.services().eks().podIdentityPort()).thenReturn(port);
        when(config.services().eks().podIdentityHost()).thenReturn(Optional.empty());
        when(config.docker().hostOverride()).thenReturn(Optional.empty());
        when(config.defaultAccountId()).thenReturn("000000000000");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            server.stop();
        }
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    /** Natively without docker0, as on Docker Desktop: loopback, where host.docker.internal is delivered. */
    private EksPodIdentityBindAddresses loopbackOnly() {
        ContainerDetector detector = mock(ContainerDetector.class);
        DockerBridgeAddress bridge = mock(DockerBridgeAddress.class);
        when(bridge.resolve()).thenReturn(Optional.empty());
        return new EksPodIdentityBindAddresses(config, detector, bridge, null, address -> true);
    }

    private void start(HostListenerAddresses guard) throws Exception {
        server = new EksPodIdentityServer(vertx, config, header -> exchange.apply(header), loopbackOnly(), guard,
                null);
        server.start().get(10, TimeUnit.SECONDS);
    }

    private HttpResponse<String> send(String method, String path, String authorization) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5)).method(method, HttpRequest.BodyPublishers.noBody());
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
                .send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theCredentialsPathAnswersAsTheExchangeDoes() throws Exception {
        start(null);

        HttpResponse<String> answered = send("GET", "/v1/credentials", "pod-token");

        assertEquals(200, answered.statusCode());
        assertEquals("application/json", answered.headers().firstValue("content-type").orElse(""));
        assertTrue(answered.body().contains("\"AccessKeyId\":\"ASIAEXAMPLE\""), answered.body());
        assertEquals(List.of("pod-token"), exchanged);
    }

    /** Every status and body the exchange gives comes through as it is, a 404 among them. */
    @Test
    void anExchangeRefusalKeepsItsStatusAndBody() throws Exception {
        exchange = header -> Response.status(404)
                .entity("ResourceNotFoundException: No association found for service account: app\n")
                .type(MediaType.TEXT_PLAIN).build();
        start(null);

        HttpResponse<String> answered = send("GET", "/v1/credentials", "pod-token");

        assertEquals(404, answered.statusCode());
        assertEquals("ResourceNotFoundException: No association found for service account: app\n", answered.body());
        assertEquals("text/plain", answered.headers().firstValue("content-type").orElse(""));
    }

    /**
     * What a pod reaching {@code 169.254.170.23} asks for anything but its credentials gets nothing: not the API, not
     * Floci's own endpoints, not another link-local service's paths.
     */
    @Test
    void everyOtherPathIsAnEmptyNotFoundThatNeverReachesTheExchange() throws Exception {
        start(null);

        for (String path : List.of("/", "/?Action=ListUsers&Version=2010-05-08", "/_floci/health",
                "/2015-03-31/functions", "/latest/meta-data/", "/v1/credentials/extra", "/v2/credentials/abc")) {
            HttpResponse<String> answered = send("GET", path, "pod-token");
            assertEquals(404, answered.statusCode(), path);
            assertEquals("", answered.body(), path);
        }
        assertEquals(List.of(), exchanged);
    }

    @Test
    void anotherMethodOnTheCredentialsPathIsRefused() throws Exception {
        start(null);

        for (String method : List.of("POST", "PUT", "DELETE")) {
            HttpResponse<String> answered = send(method, "/v1/credentials", "pod-token");
            assertEquals(405, answered.statusCode(), method);
        }
        assertEquals(List.of(), exchanged);
    }

    /** The server admits through its own guard: a peer the guard refuses gets its connection closed. */
    @Test
    void aPeerTheServersGuardRefusesIsClosedBeforeTheExchange() throws Exception {
        HostListenerAddresses guard = mock(HostListenerAddresses.class);
        when(guard.verdict(any(InetAddress.class), any(InetAddress.class)))
                .thenReturn(ConnectionAdmission.Verdict.REFUSE);
        start(guard);

        assertThrows(IOException.class, () -> send("GET", "/v1/credentials", "pod-token"));
        assertEquals(List.of(), exchanged);
    }

    /** A port another process holds fails the start, so no forward is set up to target it, nor the API instead. */
    @Test
    void aTakenPortFailsTheStartClosed() throws Exception {
        try (ServerSocket taken = new ServerSocket()) {
            taken.bind(new InetSocketAddress("127.0.0.1", port));
            server = new EksPodIdentityServer(vertx, config, exchange, loopbackOnly(), null, null);

            CompletableFuture<Void> started = server.start();

            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> started.get(10, TimeUnit.SECONDS));
            assertInstanceOf(IOException.class, failure.getCause());
            assertFalse(server.listenAddresses().contains("0.0.0.0"));
        }
    }

    /**
     * Built as CDI builds it, in a container whose API listens on a wildcard as the Docker images' does, the server
     * guards Floci's container address through a guard of its own, while the shared guard every other listener is
     * checked against still admits a client there, as through a port published to another listener.
     */
    @Test
    @SuppressWarnings("unchecked")
    void theServerGuardsItsAddressesThroughItsOwnGuardNeverTheSharedOne() throws Exception {
        ContainerDetector inContainer = mock(ContainerDetector.class);
        when(inContainer.isRunningInContainer()).thenReturn(true);
        DockerBridgeAddress noBridge = mock(DockerBridgeAddress.class);
        when(noBridge.resolve()).thenReturn(Optional.empty());
        CurrentContainerNetworkResolver current = mock(CurrentContainerNetworkResolver.class);
        when(current.resolveListenerAddresses()).thenReturn(Map.of("floci-net", "10.99.0.5"));
        HostListenerAddresses shared = new HostListenerAddresses(config, () -> "0.0.0.0", inContainer, noBridge,
                address -> true, () -> Map.of("floci-net", "10.99.0.5"), List::of, new DockerNetworkSubnets());
        server = new EksPodIdentityServer(vertx, config, mock(Instance.class),
                new EksPodIdentityBindAddresses(config, inContainer, noBridge, current, address -> true), shared);
        try {
            server.start().get(10, TimeUnit.SECONDS);
        } catch (ExecutionException expected) {
            // 10.99.0.5 is no address of this test host: the guard is set before any bind.
        }
        InetAddress container = InetAddress.getByName("10.99.0.5");
        InetAddress lanClient = InetAddress.getByName("192.0.2.50");

        assertNotEquals(ConnectionAdmission.Verdict.ADMIT, server.admission().verdict(container, lanClient),
                "the server checks a source on no Docker network");
        assertEquals(ConnectionAdmission.Verdict.ADMIT, shared.verdict(container, lanClient),
                "the shared guard still admits it, for the other listeners");
    }

    /** Never a wildcard, even with the API on one: loopback natively, without docker0. */
    @Test
    void theServerListensOnLoopbackNeverEveryAddress() throws Exception {
        start(null);

        assertEquals(Set.of("127.0.0.1"), server.listenAddresses());
    }
}
