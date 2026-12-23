package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.floci.core.docker.ContainerDetector;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The fork's addition to the ECS task-role credentials server: bridge-side admission on the listeners upstream's
 * {@code NetworkListeners} opens. 127.0.0.2 stands for the {@code docker0} address.
 */
@ResourceLock(ParallelLocks.PORTS)
@EnabledOnOs(OS.LINUX)
class EcsTaskRoleCredentialsServerAdmissionTest {

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final DockerBridgeAddress bridge = mock(DockerBridgeAddress.class);
    private final Vertx vertx = Vertx.vertx();
    private EcsTaskRoleCredentialsServer server;
    private int port;

    @BeforeEach
    void config() throws IOException {
        port = FreePorts.anyInterfacePort();
        when(config.services().ecs().taskRoleCredentials().port()).thenReturn(port);
        when(config.services().ecs().taskRoleCredentials().host()).thenReturn(Optional.empty());
        when(detector.isRunningInContainer()).thenReturn(false);
        when(bridge.resolve()).thenReturn(Optional.of("127.0.0.2"));
    }

    @AfterEach
    void close() throws Exception {
        if (server != null) {
            server.stop();
        }
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private EcsTaskRoleCredentialsBindAddresses bindAddresses() {
        return new EcsTaskRoleCredentialsBindAddresses(config, () -> "127.0.0.1", detector, bridge,
                mock(CurrentContainerNetworkResolver.class), address -> address.startsWith("127."));
    }

    private HostListenerAddresses hostListeners() {
        return hostListeners(List.of("172.17.0.0/16"));
    }

    /** The host's listener addresses, deciding as they do, with {@code dockerSubnets} the Docker networks' subnets. */
    private HostListenerAddresses hostListeners(List<String> dockerSubnets) {
        return new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge, address -> false, Map::of,
                () -> dockerSubnets);
    }

    /**
     * Every listener's requests pass the admission first, and the addresses the server is given are offered to the
     * bridge-side guard. The admission here refuses whatever arrives at 127.0.0.2, as a refused source on the bridge
     * address would be: this host's own clients are admitted there, so a real refusal cannot come from loopback.
     */
    @Test
    void everyRequestPassesTheAdmissionAndTheGivenAddressesAreOfferedToTheGuard() throws Exception {
        List<String> offered = new CopyOnWriteArrayList<>();
        HostListenerAddresses refusingTheBridge = new HostListenerAddresses(config, () -> "127.0.0.1", detector,
                bridge, address -> false, Map::of, () -> List.of()) {
            @Override
            public Verdict verdict(InetAddress local, InetAddress peer) {
                return "127.0.0.2".equals(local.getHostAddress()) ? Verdict.REFUSE : Verdict.ADMIT;
            }

            @Override
            public void guardBridgeSideIfBridge(String address) {
                offered.add(address);
            }
        };
        server = new EcsTaskRoleCredentialsServer(vertx, config, mock(EcsTaskRoleCredentials.class), null, null,
                bindAddresses(), refusingTheBridge, null);
        server.start().get(10, TimeUnit.SECONDS);

        assertEquals(404, status("127.0.0.1"));
        assertThrows(IOException.class, () -> status("127.0.0.2"), "a refused connection is closed");
        assertTrue(offered.contains("127.0.0.2"), "the docker0 address is offered to the guard: " + offered);
    }

    /** The control: built without the host's listener addresses, as outside CDI, every connection is served. */
    @Test
    void aServerBuiltWithoutTheHostsListenerAddressesAdmitsEveryConnection() throws Exception {
        server = new EcsTaskRoleCredentialsServer(vertx, config, mock(EcsTaskRoleCredentials.class), null, null,
                bindAddresses(), null, null);
        server.start().get(10, TimeUnit.SECONDS);

        assertEquals(404, status("127.0.0.2"));
    }

    /**
     * Only the bridge side as the host's listener addresses see it is guarded: the {@code docker0} address, not another
     * address of this host. Loopback is never guarded at all.
     */
    @Test
    void onlyTheDockerBridgeAddressIsPutOnTheBridgeSide() throws Exception {
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        HostListenerAddresses addresses = hostListeners();
        InetAddress lan = InetAddress.getByName("192.0.2.9");

        addresses.guardBridgeSideIfBridge("127.0.0.1");
        addresses.guardBridgeSideIfBridge("10.0.0.5");
        addresses.guardBridgeSideIfBridge("172.17.0.1");

        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.verdict(InetAddress.getByName("127.0.0.1"), lan));
        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.verdict(InetAddress.getByName("10.0.0.5"), lan));
        assertNotEquals(ConnectionAdmission.Verdict.ADMIT,
                addresses.verdict(InetAddress.getByName("172.17.0.1"), lan));
    }

    /**
     * In a container, an own network address the bind addresses gave is guarded from that answer alone: a second read
     * of Docker that fails must not leave it open. Loopback and the Docker host override are still left alone.
     */
    @Test
    void anOwnNetworkAddressIsGuardedEvenWhenDockerCannotBeReadAgain() throws Exception {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(bridge.resolve()).thenReturn(Optional.empty());
        when(config.docker().hostOverride()).thenReturn(Optional.of("10.0.0.9"));
        HostListenerAddresses addresses = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                address -> false, () -> {
                    throw new IllegalStateException("Docker is not reachable");
                }, () -> List.of());
        InetAddress lan = InetAddress.getByName("192.0.2.9");

        addresses.guardBridgeSideIfBridge("172.18.0.5");
        addresses.guardBridgeSideIfBridge("10.0.0.9");
        addresses.guardBridgeSideIfBridge("127.0.0.1");

        assertNotEquals(ConnectionAdmission.Verdict.ADMIT,
                addresses.verdict(InetAddress.getByName("172.18.0.5"), lan));
        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.verdict(InetAddress.getByName("10.0.0.9"), lan));
        assertEquals(ConnectionAdmission.Verdict.ADMIT, addresses.verdict(InetAddress.getByName("127.0.0.1"), lan));
    }

    /**
     * Decided by the host's listener addresses themselves, on a {@code docker0} address put on the bridge side as the
     * server puts the addresses it is given: a source on a task's Docker network is admitted, and a source on no
     * Docker network, such as a LAN host routing that address through this host, is refused. (Loopback is never on
     * the bridge side, so this is decided without a listener there.)
     */
    @Test
    void onAGuardedBridgeAddressATaskNetworkIsAdmittedAndAStrangerRefused() throws Exception {
        when(bridge.resolve()).thenReturn(Optional.of("172.17.0.1"));
        HostListenerAddresses addresses = hostListeners(List.of("172.17.0.0/16"));

        addresses.guardBridgeSideIfBridge("172.17.0.1");

        assertTrue(addresses.admits(InetAddress.getByName("172.17.0.1"), InetAddress.getByName("172.17.0.5")));
        assertFalse(addresses.admits(InetAddress.getByName("172.17.0.1"), InetAddress.getByName("192.0.2.9")));
    }

    /**
     * A configured host is the operator's choice: the one address, listened on and served as before, and offered to
     * no bridge-side guard.
     */
    @Test
    void aConfiguredHostIsListenedOnAsBeforeAndNotGuarded() throws Exception {
        when(config.services().ecs().taskRoleCredentials().host()).thenReturn(Optional.of("127.0.0.2"));
        List<String> offered = new CopyOnWriteArrayList<>();
        HostListenerAddresses recording = new HostListenerAddresses(config, () -> "127.0.0.1", detector, bridge,
                address -> false, Map::of, () -> List.of("172.17.0.0/16")) {
            @Override
            public void guardBridgeSideIfBridge(String address) {
                offered.add(address);
            }
        };
        server = new EcsTaskRoleCredentialsServer(vertx, config, mock(EcsTaskRoleCredentials.class), null, null,
                bindAddresses(), recording, null);
        server.start().get(10, TimeUnit.SECONDS);

        assertEquals(Set.of("127.0.0.2"), server.listenAddresses());
        assertEquals(404, status("127.0.0.2"));
        assertEquals(List.of(), offered, "a configured host is not put on the bridge side");
    }

    private int status(String address) throws IOException, InterruptedException {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://" + address + ":" + port
                                    + "/v2/credentials/unknown"))
                            .timeout(Duration.ofSeconds(2)).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }
}
