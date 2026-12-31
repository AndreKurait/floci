package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.core.common.docker.DockerUnavailableException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.BindException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HostStartFailureTest {

    private static final String CREATE = "Status 500: {\"message\":\"failed to create task for container: failed to "
            + "create shim task: OCI runtime create failed: runc create failed: unable to start container process: ";
    private static final String UNIT = "unable to apply cgroup configuration: unable to start unit "
            + "\\\"docker-1.scope\\\" (properties [{Name:Slice Value:\\\"system.slice\\\"}]): ";

    private static boolean hostFault(Exception cause) {
        return HostStartFailure.isCauseOf(new IllegalStateException("launch failed", cause));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            UNIT + "Remote peer disconnected: unknown",
            UNIT + "Timeout waiting for systemd to create docker-1.scope: unknown",
            "error during container init: error setting cgroup config for procHooks process: "
                    + "unable to set unit properties: Remote peer disconnected: unknown"
    })
    void aRuntimeThatLostSystemdIsTheHostsFault(String text) {
        assertTrue(hostFault(new InternalServerErrorException(CREATE + text + "\"}")));
    }

    @Test
    void anUnreachableDockerIsTheHostsFault() {
        assertTrue(hostFault(new RuntimeException(new SocketException("No such file or directory"))));
        assertTrue(hostFault(new RuntimeException(new UnknownHostException("docker.internal"))));
        assertTrue(hostFault(new RuntimeException(new DockerUnavailableException("Docker does not answer"))));
    }

    // Catches: a list that grows into "any error 500 of Docker", which would have callers retry a broken function.
    @ParameterizedTest
    @ValueSource(strings = {
            "exec: \\\"/no/such/file\\\": stat /no/such/file: no such file or directory: unknown",
            "exec /var/runtime/bootstrap: exec format error: unknown",
            "exec: \\\"Remote peer disconnected\\\": executable file not found in $PATH: unknown",
            "unable to apply cgroup configuration: cannot enter cgroupv2 with domain controllers: unknown"
    })
    void anyOtherErrorOfTheRuntimeIsNot(String text) {
        assertFalse(hostFault(new InternalServerErrorException(CREATE + text + "\"}")));
    }

    @Test
    void neitherAMissingImageNorAFullPortRangeIs() {
        assertFalse(hostFault(new NotFoundException("No such image: example")));
        assertFalse(HostStartFailure.isCauseOf(new IllegalStateException("Lambda Runtime API port pool exhausted")));
    }

    // Catches: an address the machine lacks for the Runtime API, taken for an unreachable Docker.
    @Test
    void anAddressFlociCannotBindIsNot() {
        assertFalse(hostFault(new ExecutionException(new BindException("Cannot assign requested address"))));
    }

    @Test
    void theSameTextFromElsewhereIsNot() {
        assertFalse(hostFault(new IllegalStateException(CREATE + UNIT + "Remote peer disconnected: unknown")));
    }

    @Test
    void anInitErrorOfTheFunctionStaysItsOwn() {
        LambdaInitException init = new LambdaInitException("Runtime.ExitError", "the runtime exited");
        init.initCause(new SocketException("Connection reset"));
        assertFalse(hostFault(init));
    }
}
