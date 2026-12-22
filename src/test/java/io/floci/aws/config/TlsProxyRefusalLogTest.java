package io.floci.aws.config;

import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.floci.aws.testutil.LogCapture;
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

    @BeforeEach
    void start() throws IOException {
        vertx = Vertx.vertx();
        int[] ports = FreePorts.anyInterfacePorts(2);
        tlsPort = ports[1];
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.port()).thenReturn(ports[0]);
        when(config.tls().enabled()).thenReturn(true);
        when(config.tls().httpsPort()).thenReturn(tlsPort);
        when(config.tls().awsHttpsFallbackHost()).thenReturn(Optional.empty());
        proxy = new TlsProxyServer(vertx, config, "127.0.0.1", 4510, 4511);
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

        List<String> warnings = LogCapture.warnings(LogCapture.capture(TlsProxyServer.class, () -> {
            for (int connection = 0; connection < CONNECTIONS; connection++) {
                assertFalse(handshakes("client.fixture.local"));
            }
        }));

        assertEquals(1, warnings.size(), warnings.toString());
        String warning = warnings.getFirst();
        assertTrue(warning.contains("to port " + tlsPort + ": invalid or unavailable shared TLS route: no routeWARN"),
                warning);
        assertTrue(warning.chars().noneMatch(Character::isISOControl), warning);
        assertTrue(warning.endsWith("x..."), warning);
        assertTrue(warning.length() < 400, warning);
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
