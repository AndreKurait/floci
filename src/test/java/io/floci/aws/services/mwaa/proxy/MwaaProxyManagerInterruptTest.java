package io.floci.aws.services.mwaa.proxy;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.tls.TlsConfigurationRegistry;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A start interrupted while the proxy binds fails, and leaves the interrupt for whoever runs the thread. */
@ResourceLock(ParallelLocks.PORTS)
class MwaaProxyManagerInterruptTest {

    private Vertx vertx;
    private MwaaProxyManager manager;
    private final EmulatorConfig config = mock(EmulatorConfig.class);
    private final EmulatorConfig.TlsConfig tlsConfig = mock(EmulatorConfig.TlsConfig.class);

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
        when(config.tls()).thenReturn(tlsConfig);
        manager = new MwaaProxyManager(vertx, config, mock(TlsConfigurationRegistry.class));
    }

    @AfterEach
    void tearDown() throws Exception {
        manager.stopAll();
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void aStartInterruptedWhileTheProxyBindsKeepsTheThreadsInterrupt() throws Exception {
        int port = FreePorts.anyInterfacePort();
        Thread.currentThread().interrupt();
        RuntimeException failure;
        boolean interrupted;
        try {
            failure = assertThrows(RuntimeException.class, () -> manager.startProxy("env1", port, "127.0.0.1", 1,
                    (environmentName, token) -> false, command -> new ContainerExec.Result(0, "", "", false),
                    (environmentName, token) -> Optional.empty(),
                    new MwaaWebProxy.AirflowAccount("admin", "pw", "2.10.5"), null, () -> null));
        } finally {
            // Read and cleared here, so the interrupt reaches no other test on this thread.
            interrupted = Thread.interrupted();
        }

        assertInstanceOf(InterruptedException.class, failure.getCause());
        assertTrue(interrupted, "the start keeps the thread's interrupt");
    }
}
