package io.floci.aws.services.proxies;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.auth.IamAuthTokenAuthorizer;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.services.dsql.DsqlPrincipals;
import io.floci.aws.services.dsql.dataplane.DsqlDatabases;
import io.floci.aws.services.dsql.dataplane.DsqlEndpoint;
import io.floci.aws.services.dsql.dataplane.DsqlTlsCertificates;
import io.floci.aws.services.dsql.model.DsqlCluster;
import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.elasticache.proxy.ElastiCacheAuthProxy;
import io.floci.aws.services.elasticache.proxy.ElastiCacheProxyManager;
import io.floci.aws.services.elasticache.proxy.ElastiCacheTlsCertificates;
import io.floci.aws.services.elasticache.proxy.SigV4Validator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.memorydb.proxy.MemoryDbAuthProxy;
import io.floci.aws.services.memorydb.proxy.MemoryDbProxyManager;
import io.floci.aws.services.neptune.model.NeptuneDbType;
import io.floci.aws.services.neptune.proxy.NeptuneAccess;
import io.floci.aws.services.neptune.proxy.NeptuneGremlinProxy;
import io.floci.aws.services.neptune.proxy.NeptuneProxyManager;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.proxy.PasswordValidator;
import io.floci.aws.services.rds.proxy.RdsAuthProxy;
import io.floci.aws.services.rds.proxy.RdsProxyTlsCertificates;
import io.floci.aws.services.rds.proxy.RdsSigV4Validator;
import io.floci.aws.services.redshift.proxy.RedshiftAuthProxy;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.floci.aws.testutil.RefusingListenerAddresses;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The sockets the database auth proxies open, on real addresses of this host: 127.0.0.2 stands for the Docker bridge
 * address a proxy is given, or for an address of the host a proxy built outside CDI must not answer on.
 */
@ResourceLock(ParallelLocks.PORTS)
class DatabaseProxyListenersTest {

    @Test
    void elastiCacheProxiesOfAManagerBuiltOutsideCdiListenOnLoopbackOnly() throws Exception {
        int port = FreePorts.anyInterfacePort();
        ElastiCacheProxyManager manager = new ElastiCacheProxyManager(mock(SigV4Validator.class),
                mock(ElastiCacheTlsCertificates.class));
        manager.startProxy("group", AuthMode.NO_AUTH, port, "127.0.0.1", 1,
                mock(ElastiCacheAuthProxy.PasswordValidator.class));
        try {
            assertTrue(accepts("127.0.0.1", port));
            assertFalse(accepts("127.0.0.2", port), "another address of this host must not reach the proxy");
        } finally {
            manager.stopProxy("group");
        }
    }

    @Test
    void memoryDbProxiesOfAManagerBuiltOutsideCdiListenOnLoopbackOnly() throws Exception {
        int port = FreePorts.anyInterfacePort();
        MemoryDbProxyManager manager = new MemoryDbProxyManager();
        manager.startProxy("cluster", false, port, "127.0.0.1", 1, mock(MemoryDbAuthProxy.AuthValidator.class));
        try {
            assertTrue(accepts("127.0.0.1", port));
            assertFalse(accepts("127.0.0.2", port), "another address of this host must not reach the proxy");
        } finally {
            manager.stopProxy("cluster");
        }
    }

    @Test
    void neptuneProxiesOfAManagerBuiltOutsideCdiListenOnLoopbackOnly() throws Exception {
        int port = FreePorts.anyInterfacePort();
        NeptuneProxyManager manager = new NeptuneProxyManager();
        manager.startProxy("cluster", port, "127.0.0.1", 1, NeptuneDbType.GREMLIN, NeptuneAccess::open,
                () -> null);
        try {
            assertTrue(accepts("127.0.0.1", port));
            assertFalse(accepts("127.0.0.2", port), "another address of this host must not reach the proxy");
        } finally {
            manager.stopProxy("cluster");
        }
    }

    @Test
    void aManagerListensOnEveryAddressItIsGiven() throws Exception {
        int port = FreePorts.anyInterfacePort();
        NeptuneProxyManager manager = new NeptuneProxyManager(HostListenerAddresses.fixed("127.0.0.1", "127.0.0.2"),
                null);
        manager.startProxy("cluster", port, "127.0.0.1", 1, NeptuneDbType.GREMLIN, NeptuneAccess::open,
                () -> null);
        try {
            assertTrue(accepts("127.0.0.1", port));
            assertTrue(accepts("127.0.0.2", port), "the bridge address the containers Floci starts use");
            assertFalse(accepts("127.0.0.3", port));
        } finally {
            manager.stopProxy("cluster");
        }
        awaitRefused("127.0.0.1", port);
        awaitRefused("127.0.0.2", port);
    }

    @Test
    void aProxyThatCannotBindEveryAddressBindsNone() throws Exception {
        int port = FreePorts.anyInterfacePort();
        NeptuneGremlinProxy proxy = new NeptuneGremlinProxy("cluster", "127.0.0.1", 1);
        try (ServerSocket taken = new ServerSocket()) {
            taken.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.2"), port));
            boolean failed = false;
            try {
                proxy.start(port, List.of(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("127.0.0.2")));
            } catch (IOException expected) {
                failed = true;
            }
            assertTrue(failed, "a taken address fails the start");
            assertFalse(accepts("127.0.0.1", port), "the address bound before the failure is closed again");
        } finally {
            proxy.stop();
        }
    }

    /** A connection its admission refuses, as one on the bridge address from no Docker network, is closed. */
    @Test
    void aProxyClosesAConnectionItsAdmissionRefuses() throws Exception {
        try (ServerSocket backend = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            Thread.ofVirtual().start(() -> {
                while (!backend.isClosed()) {
                    try {
                        Socket accepted = backend.accept();
                        accepted.getOutputStream().write("hi".getBytes(StandardCharsets.US_ASCII));
                        accepted.getOutputStream().flush();
                    } catch (IOException closed) {
                        return;
                    }
                }
            });
            int port = FreePorts.anyInterfacePort();
            NeptuneProxyManager manager = new NeptuneProxyManager(new RefusingListenerAddresses(), null);
            // Bolt's proxy, which relays the backend's greeting as it comes.
            manager.startProxy("cluster", port, "127.0.0.1", backend.getLocalPort(), NeptuneDbType.NEO4J,
                    NeptuneAccess::open, () -> null);
            try {
                assertTrue(greeting(RefusingListenerAddresses.OPEN, port).equals("hi"));
                assertTrue(greeting(RefusingListenerAddresses.BRIDGE, port).isEmpty(),
                        "the refused connection is closed before it reaches the backend");
            } finally {
                manager.stopProxy("cluster");
            }
        }
    }

    private static String greeting(String address, int port) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), 1000);
            socket.setSoTimeout(3000);
            byte[] read = new byte[2];
            int total = 0;
            try {
                InputStream in = socket.getInputStream();
                while (total < 2) {
                    int n = in.read(read, total, 2 - total);
                    if (n < 0) {
                        break;
                    }
                    total += n;
                }
            } catch (IOException closed) {
                // closed by the proxy
            }
            return new String(read, 0, total, StandardCharsets.US_ASCII);
        }
    }

    /** A proxy started on a port alone, outside its manager, listens on loopback, never every address as it did. */
    @Test
    void aProxyStartedOnAPortAloneListensOnLoopbackOnly() throws Exception {
        List<ThrowingStart> proxies = List.of(
                port -> {
                    RdsAuthProxy proxy = new RdsAuthProxy("db", "localhost", 1, "runtime:db", DatabaseEngine.POSTGRES,
                            false, "admin", "secret", "app", mock(RdsSigV4Validator.class),
                            mock(RdsProxyTlsCertificates.class), (user, password) -> true, 5000, 5000, 10);
                    proxy.start(port);
                    return proxy::stop;
                },
                port -> {
                    RedshiftAuthProxy proxy = new RedshiftAuthProxy("111111111111:c1", "localhost", 1, "admin",
                            "secret", "dev", mock(RdsSigV4Validator.class), mock(RdsProxyTlsCertificates.class),
                            (user, password) -> PasswordValidator.AuthResult.REJECT, mock(S3Service.class),
                            mock(IamService.class), 5000, 5000, 10);
                    proxy.start(port);
                    return proxy::stop;
                },
                port -> {
                    ElastiCacheAuthProxy proxy = new ElastiCacheAuthProxy("group", AuthMode.NO_AUTH, "127.0.0.1", 1,
                            mock(ElastiCacheAuthProxy.PasswordValidator.class), mock(SigV4Validator.class));
                    proxy.start(port);
                    return proxy::stop;
                },
                port -> {
                    NeptuneGremlinProxy proxy = new NeptuneGremlinProxy("cluster", "127.0.0.1", 1);
                    proxy.start(port);
                    return proxy::stop;
                });
        for (ThrowingStart start : proxies) {
            int port = FreePorts.anyInterfacePort();
            Runnable stop = start.start(port);
            try {
                assertTrue(accepts("127.0.0.1", port));
                assertFalse(accepts("127.0.0.2", port), "another address of this host must not reach the proxy");
            } finally {
                stop.run();
            }
        }
    }

    @FunctionalInterface
    private interface ThrowingStart {
        Runnable start(int port) throws Exception;
    }

    /**
     * A connection still waiting to be admitted, as one waiting for a read of Docker's networks, holds none of the
     * proxy's connection permits: with a limit of one, a connection admitted meanwhile is served, not refused.
     */
    @Test
    void aConnectionWaitingForAdmissionTakesNoConnectionPermit() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        ConnectionAdmission slowOnTheBridge = new ConnectionAdmission() {
            @Override
            public Verdict verdict(InetAddress local, InetAddress peer) {
                return Verdict.READ_DOCKER;
            }

            @Override
            public boolean admits(InetAddress local, InetAddress peer) {
                if (!RefusingListenerAddresses.BRIDGE.equals(local.getHostAddress())) {
                    return true;
                }
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return false;
            }
        };
        int port = FreePorts.anyInterfacePort();
        RdsAuthProxy proxy = new RdsAuthProxy("db", "localhost", 1, "runtime:db", DatabaseEngine.POSTGRES, false,
                "admin", "secret", "app", mock(RdsSigV4Validator.class), mock(RdsProxyTlsCertificates.class),
                (user, password) -> true, 5000, 5000, 1);
        proxy.start(port, List.of(InetAddress.getByName(RefusingListenerAddresses.OPEN),
                InetAddress.getByName(RefusingListenerAddresses.BRIDGE)), slowOnTheBridge);
        try (Socket waiting = new Socket(); Socket admitted = new Socket()) {
            waiting.connect(new InetSocketAddress(RefusingListenerAddresses.BRIDGE, port), 1000);
            Thread.sleep(200);
            admitted.connect(new InetSocketAddress(RefusingListenerAddresses.OPEN, port), 1000);
            admitted.setSoTimeout(700);
            assertThrows(SocketTimeoutException.class, () -> admitted.getInputStream().read(),
                    "served, waiting for its startup message, rather than closed for want of a permit");
        } finally {
            release.countDown();
            proxy.stop();
        }
    }

    /**
     * Each connection waits to be admitted on its own, not on its listener's accept loop: at one address, a second
     * connection is asked about while the first still waits, so the two can share one read of Docker.
     */
    @Test
    void aConnectionWaitingForAdmissionHoldsNoOtherBackAtTheSameAddress() throws Exception {
        List<GuardedStart> proxies = List.of(
                (port, addresses, admission) -> {
                    RdsAuthProxy proxy = new RdsAuthProxy("db", "localhost", 1, "runtime:db", DatabaseEngine.POSTGRES,
                            false, "admin", "secret", "app", mock(RdsSigV4Validator.class),
                            mock(RdsProxyTlsCertificates.class), (user, password) -> true, 5000, 5000, 10);
                    proxy.start(port, addresses, admission);
                    return proxy::stop;
                },
                (port, addresses, admission) -> {
                    RedshiftAuthProxy proxy = new RedshiftAuthProxy("111111111111:c1", "localhost", 1, "admin",
                            "secret", "dev", mock(RdsSigV4Validator.class), mock(RdsProxyTlsCertificates.class),
                            (user, password) -> PasswordValidator.AuthResult.REJECT, mock(S3Service.class),
                            mock(IamService.class), 5000, 5000, 10);
                    proxy.start(port, addresses, admission);
                    return proxy::stop;
                },
                (port, addresses, admission) -> {
                    ElastiCacheAuthProxy proxy = new ElastiCacheAuthProxy("group", AuthMode.NO_AUTH, "127.0.0.1", 1,
                            mock(ElastiCacheAuthProxy.PasswordValidator.class), mock(SigV4Validator.class));
                    proxy.start(port, addresses, admission);
                    return proxy::stop;
                },
                (port, addresses, admission) -> {
                    MemoryDbAuthProxy proxy = new MemoryDbAuthProxy("cluster", false, "127.0.0.1", 1,
                            mock(MemoryDbAuthProxy.AuthValidator.class));
                    proxy.start(port, addresses, admission);
                    return proxy::stop;
                },
                (port, addresses, admission) -> {
                    NeptuneGremlinProxy proxy = new NeptuneGremlinProxy("cluster", "127.0.0.1", 1);
                    proxy.start(port, addresses, admission);
                    return proxy::stop;
                });
        for (int proxy = 0; proxy < proxies.size(); proxy++) {
            CountDownLatch asked = new CountDownLatch(2);
            ConnectionAdmission together = new ConnectionAdmission() {
                @Override
                public Verdict verdict(InetAddress local, InetAddress peer) {
                    return Verdict.READ_DOCKER;
                }

                @Override
                public boolean admits(InetAddress local, InetAddress peer) {
                    asked.countDown();
                    try {
                        asked.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return false;
                }
            };
            int port = FreePorts.anyInterfacePort();
            Runnable stop = proxies.get(proxy).start(port, List.of(InetAddress.getByName("127.0.0.1")), together);
            try (Socket first = new Socket(); Socket second = new Socket()) {
                first.connect(new InetSocketAddress("127.0.0.1", port), 1000);
                second.connect(new InetSocketAddress("127.0.0.1", port), 1000);
                assertTrue(asked.await(5, TimeUnit.SECONDS), "proxy " + proxy + " asks about one at a time");
            } finally {
                stop.run();
            }
        }
    }

    @FunctionalInterface
    private interface GuardedStart {
        Runnable start(int port, List<InetAddress> addresses, ConnectionAdmission admission) throws Exception;
    }

    @Test
    void theDsqlEndpointBuiltOutsideCdiListensOnLoopbackOnly() throws Exception {
        int port = FreePorts.anyInterfacePort();
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().dsql().port()).thenReturn(port);
        DsqlEndpoint endpoint = new DsqlEndpoint(mock(DsqlTlsCertificates.class), mock(IamService.class),
                mock(IamAuthTokenAuthorizer.class), mock(DsqlPrincipals.class), config, Clock.systemUTC());
        DsqlCluster cluster = new DsqlCluster();
        cluster.setEndpoint("abc.dsql.us-east-1.localhost.floci.io");
        try {
            endpoint.register(cluster, new DsqlDatabases.Backend("127.0.0.1", 1, "postgres", "postgres", null, null, null));
            assertTrue(accepts("127.0.0.1", port));
            assertFalse(accepts("127.0.0.2", port), "another address of this host must not reach the endpoint");
        } finally {
            endpoint.stop();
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

    private static void awaitRefused(String address, int port) throws InterruptedException {
        for (int attempt = 0; attempt < 100 && accepts(address, port); attempt++) {
            Thread.sleep(50);
        }
        assertFalse(accepts(address, port), address + " still listens");
    }
}
