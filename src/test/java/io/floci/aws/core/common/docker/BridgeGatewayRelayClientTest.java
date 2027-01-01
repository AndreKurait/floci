package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.floci.core.docker.ContainerDetector;
import io.vertx.core.Vertx;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.SocketAddress;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The client of a connection the relay makes to the API, which the API sees come from an address of the relay's. */
@Timeout(30)
@ResourceLock(ParallelLocks.PORTS)
class BridgeGatewayRelayClientTest {

    /** Stands for the default bridge's gateway, an address of this host. */
    private static final String GATEWAY = "127.0.0.2";
    private static final String CONTAINER = "127.0.0.9";
    /** A client on this host. */
    private static final SocketAddress DIRECT = SocketAddress.inetSocketAddress(41000, "127.0.0.1");

    private final Vertx vertx = Vertx.vertx();

    @AfterEach
    void close() {
        vertx.close().toCompletionStage().toCompletableFuture().join();
    }

    // Catches: every container that dials the relay taken for this host, which every VPC's load balancer admits.
    @Test
    void theClientOfARelayedConnectionIsTheContainerThatDialledTheRelay() throws Exception {
        int port = FreePorts.anyInterfacePort();
        BlockingQueue<SocketAddress> accepted = new LinkedBlockingQueue<>();
        BridgeGatewayRelay relay = relay(port);
        BlockingQueue<SocketAddress> clients = new LinkedBlockingQueue<>();
        NetServer api = vertx.createNetServer().connectHandler(socket -> socket.handler(data -> {
            accepted.add(socket.remoteAddress());
            clients.add(relay.clientOf(socket.remoteAddress()));
        }));
        api.listen(port, "127.0.0.1").toCompletionStage().toCompletableFuture().join();
        relay.start();

        SocketAddress peer;
        try (Socket container = connect(port)) {
            container.getOutputStream().write("hi".getBytes());
            container.getOutputStream().flush();
            peer = accepted.poll(10, TimeUnit.SECONDS);
            SocketAddress client = clients.poll(10, TimeUnit.SECONDS);
            assertNotNull(peer);
            assertNotNull(client);
            assertEquals(BridgeGatewayRelay.ADDRESS, peer.hostAddress());
            assertEquals(CONTAINER, client.hostAddress());
            assertEquals(container.getLocalPort(), client.port());
        }
        // A request may be handled once its connection is closed: nothing tells whose it was, but not this host's.
        while (relay.clientOf(peer) != null) {
            Thread.sleep(10);
        }
        assertSame(DIRECT, relay.clientOf(DIRECT));
        assertNull(relay.clientOf(null));
        assertTrue(relay.relaysTo(port));
        assertFalse(relay.relaysTo(port + 1));
        InetAddress gateway = InetAddress.getByName(GATEWAY);
        assertTrue(relay.listensOn(gateway, port));
        assertFalse(relay.listensOn(gateway, port + 1));
        assertFalse(relay.listensOn(InetAddress.getByName(CONTAINER), port));
        relay.onStop(null);
    }

    // Catches: a container's connection taken for this host's with the API on ::1, the one loopback address of IPv6.
    @Test
    void withTheApiOnTheIpv6LoopbackAPeerThereWithoutARecordIsUnknown() throws Exception {
        int port = FreePorts.anyInterfacePort();
        SocketAddress peer = SocketAddress.inetSocketAddress(41000, "::1");
        BridgeGatewayRelay relay = relay(port, "::1");
        assertSame(peer, relay.clientOf(peer), "nothing is relayed yet");
        assertFalse(relay.relaysTo(port));

        InetAddress gateway = InetAddress.getByName(GATEWAY);
        assertFalse(relay.listensOn(gateway, port));
        relay.relayOn(GATEWAY, List.of()).get(10, TimeUnit.SECONDS);
        assertTrue(relay.listensOn(gateway, port));

        assertNull(relay.clientOf(peer));
        assertSame(DIRECT, relay.clientOf(DIRECT));
        relay.leave(GATEWAY);
        assertFalse(relay.listensOn(gateway, port));
        relay.onStop(null);
    }

    private static Socket connect(int port) throws Exception {
        for (int attempt = 0; ; attempt++) {
            try {
                return new Socket(InetAddress.getByName(GATEWAY), port, InetAddress.getByName(CONTAINER), 0);
            } catch (IOException notListeningYet) {
                if (attempt == 200) {
                    throw notListeningYet;
                }
                Thread.sleep(20);
            }
        }
    }

    private BridgeGatewayRelay relay(int port) {
        return relay(port, "127.0.0.1");
    }

    private BridgeGatewayRelay relay(int port, String apiHost) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.tls().enabled()).thenReturn(false);
        Config mpConfig = mock(Config.class);
        ConfigValue host = mock(ConfigValue.class);
        when(host.getValue()).thenReturn(apiHost);
        when(mpConfig.getConfigValue("quarkus.http.host")).thenReturn(host);
        when(mpConfig.getValue("quarkus.http.port", Integer.class)).thenReturn(port);
        Network bridge = WorkloadVpcsTest.network("bridge", "127.0.0.0/8", GATEWAY);
        when(bridge.getDriver()).thenReturn("bridge");
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class, RETURNS_DEEP_STUBS);
        when(lifecycle.getDockerClient().inspectNetworkCmd().withNetworkId("bridge").exec()).thenReturn(bridge);
        when(lifecycle.getDockerClient().listNetworksCmd().exec()).thenReturn(List.of(bridge));
        TrustedNetworkDrivers trusted = mock(TrustedNetworkDrivers.class);
        when(trusted.drivers()).thenReturn(Set.of());
        return new BridgeGatewayRelay(vertx, config, mpConfig, mock(ContainerDetector.class), lifecycle, trusted);
    }
}
