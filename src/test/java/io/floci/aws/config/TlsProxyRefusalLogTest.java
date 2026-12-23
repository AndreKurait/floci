package io.floci.aws.config;

import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.floci.aws.testutil.LogCapture;
import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** How often, and as what, the TLS proxy logs the connections it closes unserved. */
@ResourceLock(ParallelLocks.PORTS)
class TlsProxyRefusalLogTest {

    private static final int CONNECTIONS = 20;

    private Vertx vertx;
    private TlsProxyServer proxy;
    private int tlsPort;
    private int httpBackendPort;

    @BeforeEach
    void start() throws IOException {
        vertx = Vertx.vertx();
        int[] ports = FreePorts.anyInterfacePorts(4);
        tlsPort = ports[1];
        httpBackendPort = ports[2];
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.port()).thenReturn(ports[0]);
        when(config.tls().enabled()).thenReturn(true);
        when(config.tls().httpsPort()).thenReturn(tlsPort);
        when(config.tls().awsHttpsFallbackHost()).thenReturn(Optional.empty());
        proxy = new TlsProxyServer(vertx, config, "127.0.0.1", ports[2], ports[3]);
        await().atMost(Duration.ofSeconds(5)).until(() -> {
            try (Socket probe = new Socket()) {
                probe.connect(new InetSocketAddress("127.0.0.1", tlsPort), 100);
                return true;
            } catch (IOException notBoundYet) {
                return false;
            }
        });
    }

    @AfterEach
    void stop() throws Exception {
        proxy.stop();
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    // Catches: any client of the shared HTTPS port setting the rate Floci's log grows at, or writing lines of its own.
    @Test
    @Timeout(60)
    void aBurstOfFailedHandshakesWarnsOnceOnOneLine() {
        assertTrue(proxy.registerTlsRoute(tlsPort, this, name -> {
            throw new IllegalStateException("no route\r\nWARN forged \u001b[31m" + "x".repeat(1_000));
        }));

        List<String> warnings = warningsAboutThisPort(() -> {
            for (int connection = 0; connection < CONNECTIONS; connection++) {
                assertFalse(handshakes("client.fixture.local"));
            }
        });

        assertEquals(1, warnings.size(), warnings.toString());
        String warning = warnings.getFirst();
        assertTrue(warning.contains("to port " + tlsPort + ": invalid or unavailable shared TLS route: no routeWARN"),
                warning);
        assertTrue(warning.chars().noneMatch(Character::isISOControl), warning);
        assertTrue(warning.endsWith("x..."), warning);
        assertTrue(warning.length() < 400, warning);
    }

    // Catches: a client that keeps calling while Floci stops filling the log with the closed HTTP server's refusals.
    @Test
    @Timeout(60)
    void connectionsTheStoppingServerRefusesAreNotWarnedAbout() {
        assertTrue(proxy.registerTlsRoute(tlsPort, this, name -> {
            throw new IllegalStateException("no route");
        }));

        assertEquals(1, warningsAboutThisPort(this::callPlain).size());
        proxy.onShutdownBegun(new ShutdownDelayInitiatedEvent());
        assertEquals(List.of(), warningsAboutThisPort(() -> {
            callPlain();
            assertFalse(handshakes("client.fixture.local"));
        }));
    }

    /**
     * The warnings the proxy logs about this test's own connections while {@code action} runs: a refusal names the
     * port it was made to, a backend that does not answer names its own. The server logs them from its own thread,
     * and another class's proxy may log meanwhile, so the ports tell them apart.
     */
    private List<String> warningsAboutThisPort(Runnable action) {
        return LogCapture.warnings(LogCapture.capture(TlsProxyServer.class, action)).stream()
                .filter(warning -> warning.contains("to port " + tlsPort + ":")
                        || warning.contains("backend 127.0.0.1:" + httpBackendPort + ":")).toList();
    }

    /** Sends a plain request, which has no backend here, and waits until the proxy closes the connection. */
    private void callPlain() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", tlsPort), 5_000);
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            assertEquals(-1, socket.getInputStream().read());
        } catch (IOException reset) {
            // Closed with the request unread, which the client can see as a reset.
        }
    }

    /** Whether a TLS handshake for {@code serverName} succeeds; the proxy closes the connection of one it refuses. */
    private boolean handshakes(String serverName) {
        try (SSLSocket socket = (SSLSocket) SSLSocketFactory.getDefault().createSocket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", tlsPort), 5_000);
            socket.setSoTimeout(5_000);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setServerNames(List.of(new SNIHostName(serverName)));
            socket.setSSLParameters(parameters);
            socket.startHandshake();
            return true;
        } catch (IOException refused) {
            return false;
        }
    }
}
