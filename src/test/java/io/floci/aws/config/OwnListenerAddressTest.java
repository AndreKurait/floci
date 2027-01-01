package io.floci.aws.config;

import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TcpListenerProbe;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Holds what {@link TlsProxyServer} says of this host's addresses against a listener opened on the same host setting:
 * an address is Floci's own where the listener accepts a connection to it, and nowhere else.
 */
@ResourceLock(ParallelLocks.PORTS)
class OwnListenerAddressTest {

    private Vertx vertx;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
    }

    @AfterEach
    void tearDown() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @MethodSource("hosts")
    void anAddressIsFlocisWhereItsListenerAcceptsAConnection(String host) throws Exception {
        HttpServer listener = vertx.createHttpServer().requestHandler(request -> request.response().end());
        int port = listener.listen(0, host).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)
                .actualPort();
        TlsProxyServer proxy = proxyOn(host);

        Map<String, Boolean> accepted = new TreeMap<>();
        Map<String, Boolean> proxys = new TreeMap<>();
        Map<String, Boolean> apis = new TreeMap<>();
        for (InetAddress address : addressesOfThisHost()) {
            String name = address.getHostAddress();
            accepted.put(name, TcpListenerProbe.accepts(new InetSocketAddress(address, port)));
            proxys.put(name, proxy.listensOnOwn(address));
            apis.put(name, proxy.apiListensOnOwn(address));
        }

        assertTrue(accepted.containsValue(true), accepted.toString());
        assertEquals(accepted, proxys);
        assertEquals(accepted, apis);
    }

    static Stream<String> hosts() {
        return Stream.of("0.0.0.0", "127.0.0.1", "localhost", "::", "::1").filter(OwnListenerAddressTest::canListen);
    }

    /** The loopback addresses and those of every interface, as far as this host can use them. */
    private static List<InetAddress> addressesOfThisHost() throws SocketException, UnknownHostException {
        List<InetAddress> addresses = new ArrayList<>();
        for (String literal : List.of("127.0.0.1", "127.0.0.2", "::1")) {
            addresses.add(InetAddress.getByName(literal));
        }
        NetworkInterface.networkInterfaces().flatMap(NetworkInterface::inetAddresses).forEach(addresses::add);
        addresses.removeIf(address -> !canListen(address.getHostAddress()));
        return addresses;
    }

    private static boolean canListen(String host) {
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName(host))) {
            return probe.isBound();
        } catch (IOException e) {
            return false;
        }
    }

    private TlsProxyServer proxyOn(String host) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.TlsConfig tls = mock(EmulatorConfig.TlsConfig.class);
        when(config.tls()).thenReturn(tls);
        when(tls.enabled()).thenReturn(false);
        return new TlsProxyServer(vertx, config, host, 4510, 4511, new ProxyPeerAddresses());
    }
}
