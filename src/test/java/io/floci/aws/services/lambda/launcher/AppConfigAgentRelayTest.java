package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.appconfig.AppConfigAgentRegistry;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// Starts a child shell, which holds a copy of every socket the JVM has open until it execs.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class AppConfigAgentRelayTest {

    @TempDir
    Path directory;

    /** Runs the forwarding script with a stand-in socat that records its arguments and what it is sent. */
    private String run(String script, String input) throws IOException, InterruptedException {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path socat = bin.resolve("socat");
        Files.writeString(socat, "#!/bin/sh\necho \"args: $*\" > \"" + directory.resolve("received") + "\"\n"
                + "cat >> \"" + directory.resolve("received") + "\"\n");
        Files.setPosixFilePermissions(socat, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path file = directory.resolve("relay.sh");
        Files.writeString(file, script);
        ProcessBuilder builder = new ProcessBuilder("sh", file.toString());
        builder.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        builder.redirectErrorStream(true);
        Process process = builder.start();
        process.getOutputStream().write(input.getBytes(StandardCharsets.UTF_8));
        process.getOutputStream().close();
        assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        return Files.readString(directory.resolve("received"));
    }

    @Test
    void eachRequestLineGainsTheTokenInFrontOfItsPathAndNothingElseChanges() throws Exception {
        String script = AppConfigAgentRelay.forwardScript("tok123", "floci", 4566, "http", "/etc/ca.pem");
        // A header line that reads like a request line is still a header: only each request's first line changes.
        String request = "GET /applications/a/environments/e/configurations/p?flag=x HTTP/1.1\r\n"
                + "Host: localhost:2772\r\nGET /not-a-request-line\r\n\r\n"
                + "GET /applications/b/environments/e/configurations/q HTTP/1.1\r\nHost: localhost:2772\r\n\r\n";

        String received = run(script, request);

        assertEquals("args: -d -d - TCP:floci:4566\n"
                + "GET /_floci/appconfig-agent/tok123/applications/a/environments/e/configurations/p?flag=x HTTP/1.1\r\n"
                + "Host: localhost:2772\r\nGET /not-a-request-line\r\n\r\n"
                + "GET /_floci/appconfig-agent/tok123/applications/b/environments/e/configurations/q HTTP/1.1\r\n"
                + "Host: localhost:2772\r\n\r\n", received);
    }

    @Test
    void anHttpsFlociIsReachedOverTlsVerifiedAgainstTheCaBundleWorkloadsAreGiven() throws Exception {
        String received = run(AppConfigAgentRelay.forwardScript("t", "floci", 443, "https", "/etc/floci-ca-bundle.pem"),
                "GET /applications/a/environments/e/configurations/p HTTP/1.1\r\n\r\n");

        assertTrue(received.startsWith("args: -d -d - OPENSSL:floci:443,cafile=/etc/floci-ca-bundle.pem,verify=1\n"),
                received);
    }

    @Test
    void theScriptIsPinned() {
        assertEquals("""
                cr=$(printf '\\r')
                fifo=/tmp/relay-$$
                mkfifo "$fifo"
                exec 3<&0
                (
                  start=1
                  while IFS= read -r line <&3; do
                    if [ "$start" = 1 ] && [ -n "$line" ] && [ "$line" != "$cr" ]; then
                      printf '%s\\n' "${line%% *} /_floci/appconfig-agent/tok${line#* }"
                      start=0
                    else
                      printf '%s\\n' "$line"
                    fi
                    if [ -z "$line" ] || [ "$line" = "$cr" ]; then start=1; fi
                  done
                ) > "$fifo" &
                rewriter=$!
                socat -d -d - OPENSSL:floci:443,cafile=/etc/floci-ca-bundle.pem,verify=1 < "$fifo"
                kill "$rewriter" 2>/dev/null
                rm -f "$fifo"
                """, AppConfigAgentRelay.forwardScript("tok", "floci", 443, "https", "/etc/floci-ca-bundle.pem"));
    }

    /**
     * An upstream leg that fails, such as a certificate that does not verify, ends the script while the function still
     * holds its connection open, so the function sees the connection close instead of waiting on it.
     */
    @Test
    void aFailedUpstreamLegEndsTheScriptWhileTheFunctionKeepsItsConnectionOpen() throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path socat = bin.resolve("socat");
        // The leg fails only after it has read the request line, so the script cannot end before the test has written it.
        Files.writeString(socat, "#!/bin/sh\nread -r line\nexit 1\n");
        Files.setPosixFilePermissions(socat, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path file = directory.resolve("relay.sh");
        Files.writeString(file, AppConfigAgentRelay.forwardScript("t", "floci", 443, "https", "/etc/ca.pem"));
        ProcessBuilder builder = new ProcessBuilder("sh", file.toString());
        builder.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        builder.redirectErrorStream(true);
        Process process = builder.start();
        try {
            process.getOutputStream().write("GET /applications/a/environments/e/configurations/p HTTP/1.1\r\n"
                    .getBytes(StandardCharsets.UTF_8));
            process.getOutputStream().flush();

            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "the script still holds the function's connection");
        } finally {
            process.destroyForcibly();
        }
    }

    /**
     * A started relay's token serves its function, with the function's ARN and execution role session, until the relay
     * is stopped, which unregisters the token and removes the relay's container: a launch that stops its relay on
     * failure leaves no token behind.
     */
    @Test
    void startRegistersTheFunctionsTokenAndStopUnregistersIt() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.createAndStart(any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("relay-1", Map.of(), Map.of()));
        AppConfigAgentRegistry registry = new AppConfigAgentRegistry();
        AppConfigAgentRelay relays = new AppConfigAgentRelay(mock(DockerClient.class),
                mock(ContainerBuilder.class, RETURNS_DEEP_STUBS), lifecycle, registry,
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
        String function = "arn:aws:lambda:us-east-1:111122223333:function:f";

        AppConfigAgentRelay.Relay relay = relays.start("fn-1", "fn-1", "111122223333", "us-east-1", function,
                "ASIAEXAMPLE", "http://floci:4566", null);

        assertNotNull(relay);
        assertEquals(Optional.of(new AppConfigAgentRegistry.Scope("111122223333", "us-east-1", function, "ASIAEXAMPLE")),
                registry.find(relay.token()));
        relays.stop(relay);
        assertEquals(Optional.empty(), registry.find(relay.token()));
        verify(lifecycle).removeIfExists("relay-1");
    }
}
