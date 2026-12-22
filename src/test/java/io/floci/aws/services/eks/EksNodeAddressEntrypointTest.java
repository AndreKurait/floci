package io.floci.aws.services.eks;

import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EksNodeAddressEntrypointTest {

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"192.0.2.10", "192.0.2.10 2001:db8::10"})
    void anIsolatedNodeUsesItsResolvedAddresses(String addresses) throws Exception {
        List<String> arguments = List.of("server", "--node-label=team=a b");
        Launch result = launch(arguments, addresses, 0, false, null);

        assertEquals(0, result.exitCode(), result.stderr());
        assertEquals(List.of("server", "--node-label=team=a b", "--node-ip=" + addresses.replace(' ', ',')),
                result.arguments());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anExplicitNodeAddressIsPreserved(boolean separateValue) throws Exception {
        List<String> arguments = separateValue
                ? List.of("server", "--node-ip", "2001:db8::42")
                : List.of("server", "--node-ip=192.0.2.42");
        Launch result = launch(arguments, "192.0.2.10", 0, false, null);

        assertEquals(0, result.exitCode(), result.stderr());
        assertEquals(arguments, result.arguments());
    }

    @Test
    void aDefaultRouteKeepsK3sAddressSelection() throws Exception {
        List<String> arguments = List.of("server", "--disable=traefik");
        Launch result = launch(arguments, "192.0.2.10", 0, true, null);

        assertEquals(0, result.exitCode(), result.stderr());
        assertEquals(arguments, result.arguments());
    }

    @Test
    void aConfiguredNodeAddressEnvironmentIsPreserved() throws Exception {
        List<String> arguments = List.of("server");
        Launch result = launch(arguments, "192.0.2.10", 0, false, "192.0.2.42");

        assertEquals(0, result.exitCode(), result.stderr());
        assertEquals(arguments, result.arguments());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void anIsolatedNodeWithoutAnAddressStopsBeforeK3s(int hostnameExitCode) throws Exception {
        Launch result = launch(List.of("server"), "", hostnameExitCode, false, null);

        assertEquals(1, result.exitCode());
        assertTrue(result.arguments().isEmpty());
        assertTrue(result.stderr().contains("no node address"));
    }

    private Launch launch(List<String> arguments, String addresses, int hostnameExitCode,
                          boolean defaultRoute, String configuredAddress) throws Exception {
        Path capture = directory.resolve("arguments");
        Path stderr = directory.resolve("stderr");
        Path executable = directory.resolve("k3s");
        Files.writeString(executable, "#!/bin/sh\nprintf '%s\\n' \"$@\" > \"$CAPTURE_FILE\"\n");
        assertTrue(executable.toFile().setExecutable(true));
        String helpers = "mount() { :; }\n"
                + "hostname() { printf '%s' \"$NODE_ADDRESSES\"; return \"$HOSTNAME_EXIT_CODE\"; }\n"
                + "ip() { if [ \"$HAS_DEFAULT_ROUTE\" = true ]; then printf 'default via 192.0.2.1'; fi; }\n";
        Path uidMap = Files.writeString(directory.resolve("uid_map"), "0 0 4294967295\n");
        String script = helpers + EksClusterManager.nodeEntrypointScript(uidMap.toString(),
                directory.resolve("unused-cgroup").toString(),
                "'" + executable.toString().replace("'", "'\"'\"'") + "'");
        List<String> command = new ArrayList<>(List.of("sh", "-c", script, "floci-k3s"));
        command.addAll(arguments);
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().put("CAPTURE_FILE", capture.toString());
        builder.environment().put("NODE_ADDRESSES", addresses);
        builder.environment().put("HOSTNAME_EXIT_CODE", String.valueOf(hostnameExitCode));
        builder.environment().put("HAS_DEFAULT_ROUTE", String.valueOf(defaultRoute));
        builder.environment().remove("K3S_NODE_IP");
        if (configuredAddress != null) {
            builder.environment().put("K3S_NODE_IP", configuredAddress);
        }
        builder.redirectError(stderr.toFile());
        builder.redirectOutput(directory.resolve("stdout").toFile());
        Process process = builder.start();
        boolean finished = process.waitFor(5, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
        }
        assertTrue(finished, "the node entrypoint did not terminate");
        assertFalse(process.isAlive());
        return new Launch(process.exitValue(), Files.exists(capture) ? Files.readAllLines(capture) : List.of(),
                Files.readString(stderr));
    }

    private record Launch(int exitCode, List<String> arguments, String stderr) {}
}
