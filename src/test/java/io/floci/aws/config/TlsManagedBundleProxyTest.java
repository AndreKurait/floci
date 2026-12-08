package io.floci.aws.config;

import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TcpListenerProbe;
import io.floci.aws.testing.TlsTrust;
import io.floci.aws.testutil.FreePorts;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.PfxOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.TLS_CONFIG)
@ResourceLock(ParallelLocks.PORTS)
class TlsManagedBundleProxyTest {
    @TempDir
    Path directory;
    private final Map<String, String> previous = new HashMap<>();

    @BeforeEach
    void configure() {
        set("floci.tls.enabled", "true");
        set("floci.tls.self-signed", "true");
        set("floci.tls.cert-path", "");
        set("floci.tls.key-path", "");
        set("floci.dns.spoof-aws-endpoints", "true");
        set("floci.storage.persistent-path", directory.toString());
    }

    private void set(String name, String value) {
        previous.put(name, System.getProperty(name));
        System.setProperty(name, value);
    }

    @AfterEach
    void restore() {
        System.setProperty("floci.tls.enabled", "false");
        new TlsConfigSource();
        previous.forEach((name, value) -> {
            if (value == null) {
                System.clearProperty(name);
            } else {
                System.setProperty(name, value);
            }
        });
    }

    @Test
    @Timeout(30)
    void publicProxyPreservesCallerAndVerifiedHostnamesThroughTheManagedBundle() throws Exception {
        TlsConfigSource bootstrap = new TlsConfigSource();
        X509Certificate ca = FlociCertificateAuthority.loadOrCreate(directory.resolve("tls")).certificate();
        Vertx vertx = Vertx.vertx();
        NetServer backend = vertx.createNetServer(new NetServerOptions().setSsl(true).setUseProxyProtocol(true)
                .setSni(Boolean.parseBoolean(bootstrap.getValue("quarkus.tls.key-store.sni")))
                .setKeyCertOptions(new PfxOptions().setPath(bootstrap.getValue("quarkus.tls.key-store.p12.path"))
                        .setPassword(bootstrap.getValue("quarkus.tls.key-store.p12.password"))));
        TlsProxyServer proxy = null;
        try {
            backend.connectHandler(socket -> socket.handler(data -> socket.write(
                    Buffer.buffer(socket.remoteAddress().host() + ":" + socket.remoteAddress().port() + "|")
                            .appendBuffer(data)))).listen(0, "127.0.0.1")
                    .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            int port = FreePorts.loopbackIpv4Port();
            EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
            when(config.port()).thenReturn(port);
            when(config.tls().enabled()).thenReturn(true);
            when(config.tls().awsHttpsPort()).thenReturn(0);
            when(config.baseUrl()).thenReturn("https://localhost:" + port);
            proxy = new TlsProxyServer(vertx, config, "127.0.0.1", 0, backend.actualPort());
            await().pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10)).atMost(Duration.ofSeconds(10))
                    .until(() -> TcpListenerProbe.accepts(new InetSocketAddress("127.0.0.1", port)));
            for (String host : List.of("127.0.0.1", "localhost.floci.io", "oidc.eks.eu-west-1.amazonaws.com",
                    "oidc.eks.us-gov-west-1.amazonaws.com", "oidc.eks.cn-north-1.amazonaws.com.cn",
                    "registry.dkr.ecr.eu-west-1.amazonaws.com")) {
                verifiedEcho(host, port, ca);
            }
            assertThrows(SSLHandshakeException.class,
                    () -> verifiedEcho("oidc.eks.cn-north-1.amazonaws.com", port, ca));
        } finally {
            if (proxy != null) {
                proxy.stop();
            }
            backend.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    private static void verifiedEcho(String host, int port, X509Certificate ca) throws Exception {
        try (Socket plain = new Socket()) {
            plain.connect(new InetSocketAddress("127.0.0.1", port), 5000);
            try (SSLSocket tls = (SSLSocket) TlsTrust.trusting(ca).getSocketFactory()
                    .createSocket(plain, host, port, false)) {
                tls.setSoTimeout(5000);
                SSLParameters parameters = tls.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(parameters);
                tls.startHandshake();
                byte[] payload = "managed-bundle-through-proxy".getBytes(StandardCharsets.UTF_8);
                tls.getOutputStream().write(payload);
                tls.getOutputStream().flush();
                String expected = plain.getLocalAddress().getHostAddress() + ":" + plain.getLocalPort()
                        + "|" + new String(payload, StandardCharsets.UTF_8);
                byte[] reply = tls.getInputStream().readNBytes(expected.getBytes(StandardCharsets.UTF_8).length);
                assertEquals(expected, new String(reply, StandardCharsets.UTF_8), host);
            }
        }
    }
}
