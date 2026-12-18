package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.floci.core.docker.ContainerDetector;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The sockets the ECS task-role credentials server opens, on real addresses of this host. 127.0.0.2 stands for an
 * address of the host the server must not answer on, and, given as the Docker bridge address, for docker0.
 */
@ResourceLock(ParallelLocks.PORTS)
class EcsTaskRoleCredentialsServerListenersTest {

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final DockerBridgeAddress bridge = mock(DockerBridgeAddress.class);
    private final Vertx vertx = Vertx.vertx();
    private EcsTaskRoleCredentialsServer server;
    private int port;

    @BeforeEach
    void server() throws IOException {
        port = FreePorts.anyInterfacePort();
        when(config.services().ecs().taskRoleCredentials().port()).thenReturn(port);
        server = new EcsTaskRoleCredentialsServer(vertx, config, mock(EcsTaskRoleCredentials.class), null, null,
                new EcsTaskRoleCredentialsBindAddresses(config, detector, bridge));
    }

    @AfterEach
    void close() throws Exception {
        server.stop();
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void nativelyByDefaultTheServerDoesNotListenOnEveryAddress() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(false);
        when(bridge.resolve()).thenReturn(Optional.empty());

        server.start().get(10, TimeUnit.SECONDS);

        assertTrue(accepts("127.0.0.1"), "loopback, where Docker Desktop delivers host.docker.internal");
        assertFalse(accepts("127.0.0.2"), "another address of this host must not reach the server");
    }

    /** The server tests and tools build outside CDI chooses its addresses the same way, for the process it is in. */
    @Test
    void aServerBuiltOutsideCdiDoesNotListenOnEveryAddressNatively() throws Exception {
        assumeFalse(new ContainerDetector().isRunningInContainer(), "this JVM runs in a container");
        EcsTaskRoleCredentialsServer outsideCdi =
                new EcsTaskRoleCredentialsServer(vertx, config, mock(EcsTaskRoleCredentials.class));
        try {
            outsideCdi.start().get(10, TimeUnit.SECONDS);

            assertTrue(accepts("127.0.0.1"));
            assertFalse(accepts("127.0.0.2"), "another address of this host must not reach the server");
        } finally {
            outsideCdi.stop();
        }
    }

    @Test
    void nativelyTheServerListensOnTheDockerBridgeTheProxiesForwardTo() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(false);
        when(bridge.resolve()).thenReturn(Optional.of("127.0.0.2"));

        server.start().get(10, TimeUnit.SECONDS);

        assertTrue(accepts("127.0.0.1"));
        assertTrue(accepts("127.0.0.2"), "the bridge address host.docker.internal points at");
        assertFalse(accepts("127.0.0.3"));
    }

    @Test
    void inAContainerTheServerStillListensOnEveryAddress() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(true);

        server.start().get(10, TimeUnit.SECONDS);

        assertTrue(accepts("127.0.0.1"));
        assertTrue(accepts("127.0.0.2"), "a proxy reaches a containerized Floci at its address on each network");
    }

    @Test
    void aBindThatFailsOnOneAddressLeavesNoneOpenAndTheNextStartBindsThemAll() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(false);
        when(bridge.resolve()).thenReturn(Optional.of("127.0.0.2"));

        try (ServerSocket taken = new ServerSocket()) {
            taken.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.2"), port));
            assertThrows(ExecutionException.class, () -> server.start().get(10, TimeUnit.SECONDS));
            assertFalse(server.isRunning(), "a failed bind counts as no server");
            awaitRefused("127.0.0.1");
        }

        server.start().get(10, TimeUnit.SECONDS);

        assertTrue(server.isRunning());
        assertTrue(accepts("127.0.0.1"));
        assertTrue(accepts("127.0.0.2"));
    }

    @Test
    void stopClosesEveryListener() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(false);
        when(bridge.resolve()).thenReturn(Optional.of("127.0.0.2"));
        server.start().get(10, TimeUnit.SECONDS);

        server.stop();

        assertFalse(server.isRunning());
        awaitRefused("127.0.0.1");
        awaitRefused("127.0.0.2");
    }

    @Test
    void anExplicitHostOutsideLoopbackWithoutConsentOpensNothing() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(false);
        when(config.services().ecs().taskRoleCredentials().host()).thenReturn(Optional.of("0.0.0.0"));

        ExecutionException refused = assertThrows(ExecutionException.class,
                () -> server.start().get(10, TimeUnit.SECONDS));

        assertInstanceOf(IllegalStateException.class, refused.getCause());
        assertFalse(server.isRunning());
        assertFalse(accepts("127.0.0.1"));
    }

    private boolean accepts(String address) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), 1000);
            return true;
        } catch (IOException refused) {
            return false;
        }
    }

    private void awaitRefused(String address) throws InterruptedException {
        for (int attempt = 0; attempt < 100 && accepts(address); attempt++) {
            Thread.sleep(50);
        }
        assertFalse(accepts(address), address + " still listens");
    }
}
