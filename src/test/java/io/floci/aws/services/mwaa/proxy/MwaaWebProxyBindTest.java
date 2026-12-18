package io.floci.aws.services.mwaa.proxy;

import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The sockets the MWAA web proxy opens, on real addresses of this host. */
@ResourceLock(ParallelLocks.PORTS)
class MwaaWebProxyBindTest {

    private static final MwaaWebProxy.AirflowAccount NO_ACCOUNT = new MwaaWebProxy.AirflowAccount("admin", "unused");

    private final Vertx vertx = Vertx.vertx();

    @AfterEach
    void close() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private MwaaWebProxy proxy() {
        return new MwaaWebProxy("env1", vertx, "127.0.0.1", 1, (environmentName, token) -> false, null,
                (environmentName, token) -> false, NO_ACCOUNT);
    }

    /** Started on its port alone, as outside CDI, the proxy is on loopback, never every address as it was. */
    @Test
    void aProxyStartedOnItsPortAloneListensOnLoopbackOnly() throws Exception {
        int port = FreePorts.anyInterfacePort();
        MwaaWebProxy proxy = proxy();
        proxy.start(port);
        try {
            assertTrue(accepts("127.0.0.1", port));
            assertFalse(accepts("127.0.0.2", port), "another address of this host must not reach the proxy");
        } finally {
            proxy.stop();
        }
    }

    @Test
    void aProxyListensOnEveryAddressItIsGiven() throws Exception {
        int port = FreePorts.anyInterfacePort();
        MwaaWebProxy proxy = proxy();
        proxy.start(port, null, List.of("127.0.0.1", "127.0.0.2"));
        try {
            assertTrue(accepts("127.0.0.1", port));
            assertTrue(accepts("127.0.0.2", port));
            assertFalse(accepts("127.0.0.3", port));
        } finally {
            proxy.stop();
        }
    }

    private static boolean accepts(String address, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), 1000);
            return true;
        } catch (IOException refused) {
            return false;
        }
    }
}
