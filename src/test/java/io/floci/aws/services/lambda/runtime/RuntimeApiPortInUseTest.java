package io.floci.aws.services.lambda.runtime;

import io.floci.aws.services.lambda.launcher.HostStartFailure;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RuntimeApiPortInUseTest {

    // Catches: a port in use taken for an unreachable Docker, which callers would then retry for hours.
    @Test
    void aPortInUseIsNoFaultOfDocker() throws Exception {
        Vertx vertx = Vertx.vertx();
        try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            RuntimeApiServer server = new RuntimeApiServer(vertx, taken.getLocalPort(), "127.0.0.1");
            ExecutionException refused = assertThrows(ExecutionException.class,
                    () -> server.start().get(30, TimeUnit.SECONDS));
            assertInstanceOf(BindException.class, refused.getCause());
            assertFalse(HostStartFailure.isCauseOf(new RuntimeException("Failed to start RuntimeApiServer", refused)));
        } finally {
            vertx.close();
        }
    }
}
