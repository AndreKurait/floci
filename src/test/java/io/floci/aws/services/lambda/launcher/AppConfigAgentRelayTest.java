package io.floci.aws.services.lambda.launcher;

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
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

        assertEquals("args: - TCP:floci:4566\n"
                + "GET /_floci/appconfig-agent/tok123/applications/a/environments/e/configurations/p?flag=x HTTP/1.1\r\n"
                + "Host: localhost:2772\r\nGET /not-a-request-line\r\n\r\n"
                + "GET /_floci/appconfig-agent/tok123/applications/b/environments/e/configurations/q HTTP/1.1\r\n"
                + "Host: localhost:2772\r\n\r\n", received);
    }

    @Test
    void anHttpsFlociIsReachedOverTlsVerifiedAgainstTheCaBundleWorkloadsAreGiven() throws Exception {
        String received = run(AppConfigAgentRelay.forwardScript("t", "floci", 443, "https", "/etc/floci-ca-bundle.pem"),
                "GET /applications/a/environments/e/configurations/p HTTP/1.1\r\n\r\n");

        assertTrue(received.startsWith("args: - OPENSSL:floci:443,cafile=/etc/floci-ca-bundle.pem,verify=1\n"),
                received);
    }

    @Test
    void theScriptIsPinned() {
        assertEquals("""
                cr=$(printf '\\r')
                start=1
                while IFS= read -r line; do
                  if [ "$start" = 1 ] && [ -n "$line" ] && [ "$line" != "$cr" ]; then
                    printf '%s\\n' "${line%% *} /_floci/appconfig-agent/tok${line#* }"
                    start=0
                  else
                    printf '%s\\n' "$line"
                  fi
                  if [ -z "$line" ] || [ "$line" = "$cr" ]; then start=1; fi
                done | socat - OPENSSL:floci:443,cafile=/etc/floci-ca-bundle.pem,verify=1
                """, AppConfigAgentRelay.forwardScript("tok", "floci", 443, "https", "/etc/floci-ca-bundle.pem"));
    }
}
