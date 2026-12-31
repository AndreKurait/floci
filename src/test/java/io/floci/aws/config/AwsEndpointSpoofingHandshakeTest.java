package io.floci.aws.config;

import io.floci.aws.core.common.Pem;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TlsTrust;
import io.vertx.core.Vertx;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.PfxOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real hostname verification against the managed key store emitted by bootstrap. */
@ResourceLock(ParallelLocks.TLS_CONFIG)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class AwsEndpointSpoofingHandshakeTest {
    private static final List<String> PROPERTIES = List.of("floci.tls.enabled", "floci.tls.self-signed",
            "floci.storage.persistent-path", "floci.dns.spoof-aws-endpoints", "floci.default-region");

    @TempDir
    Path tempDir;
    private TlsConfigSource source;

    @BeforeEach
    void enableTls() {
        System.setProperty("floci.tls.enabled", "true");
        System.setProperty("floci.tls.self-signed", "true");
        System.setProperty("floci.storage.persistent-path", tempDir.toString());
    }

    @AfterEach
    void clearProperties() {
        PROPERTIES.forEach(System::clearProperty);
    }

    @Test
    void theEksIssuerHostPassesHostnameVerificationUnderEachRegionsSuffix() throws Exception {
        System.setProperty("floci.dns.spoof-aws-endpoints", "true");
        source = new TlsConfigSource();
        withServer((ca, port) -> {
            for (String issuerHost : List.of("oidc.eks.eu-west-1.amazonaws.com", "oidc.eks.us-gov-west-1.amazonaws.com",
                    "oidc.eks.cn-north-1.amazonaws.com.cn")) {
                assertDoesNotThrow(() -> handshake(issuerHost, ca, port), issuerHost);
            }
            assertThrows(SSLHandshakeException.class, () -> handshake("oidc.eks.cn-north-1.amazonaws.com", ca, port));
        });
    }

    @Test
    void theEcrRegistryAndTheDefaultRegionsEcrApiPassHostnameVerification() throws Exception {
        System.setProperty("floci.dns.spoof-aws-endpoints", "true");
        System.setProperty("floci.default-region", "ap-southeast-1");
        source = new TlsConfigSource();
        withServer((ca, port) -> {
            for (String ecrHost : List.of("api.ecr.ap-southeast-1.amazonaws.com",
                    "111122223333.dkr.ecr.ap-southeast-1.amazonaws.com",
                    "111122223333.dkr.ecr.eu-west-1.amazonaws.com")) {
                assertDoesNotThrow(() -> handshake(ecrHost, ca, port), ecrHost);
            }
        });
    }

    @Test
    void withoutSpoofingTheEksIssuerHostFailsHostnameVerification() throws Exception {
        source = new TlsConfigSource();
        withServer((ca, port) -> assertThrows(SSLHandshakeException.class,
                () -> handshake("oidc.eks.eu-west-1.amazonaws.com", ca, port)));
    }

    @Test
    void everyConfiguredSanKeepsItsKeyAndPassesHostnameVerificationThroughTheBundle() throws Exception {
        System.setProperty("floci.dns.spoof-aws-endpoints", "true");
        source = new TlsConfigSource();
        X509Certificate inventory = Pem.parseCertificate(Files.readString(tempDir.resolve("tls/floci-server.crt")));
        Set<String> expected = sans(inventory);
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(Path.of(source.getValue("quarkus.tls.key-store.p12.path")))) {
            store.load(input, source.getValue("quarkus.tls.key-store.p12.password").toCharArray());
        }
        Set<String> actual = new LinkedHashSet<>();
        X509Certificate ca = FlociCertificateAuthority.loadOrCreate(tempDir.resolve("tls")).certificate();
        for (String alias : Collections.list(store.aliases())) {
            X509Certificate leaf = (X509Certificate) store.getCertificate(alias);
            leaf.verify(ca.getPublicKey());
            assertArrayEquals(inventory.getPublicKey().getEncoded(), leaf.getPublicKey().getEncoded());
            int chainBytes = 0;
            for (Certificate certificate : store.getCertificateChain(alias)) {
                chainBytes += certificate.getEncoded().length;
            }
            assertTrue(chainBytes + 128 < 32768, "certificate message must fit a normal JDK client");
            actual.addAll(sans(leaf));
        }
        assertEquals(expected, actual, "splitting must neither remove nor add any SAN");
        withServer((trusted, port) -> {
            for (String name : expected) {
                String host = name.startsWith("*.") ? "probe" + name.substring(1) : name;
                assertDoesNotThrow(() -> handshake(host, trusted, port), host);
            }
            assertDoesNotThrow(() -> handshake("localhost.floci.io", trusted, port, false));
            assertThrows(SSLHandshakeException.class, () -> handshake("not-covered.example.invalid", trusted, port));
        });
    }

    private static Set<String> sans(X509Certificate certificate) throws Exception {
        Set<String> names = new LinkedHashSet<>();
        for (List<?> entry : certificate.getSubjectAlternativeNames()) {
            names.add(String.valueOf(entry.get(1)));
        }
        return names;
    }

    private void withServer(HandshakeChecks checks) throws Exception {
        FlociCertificateAuthority ca = FlociCertificateAuthority.loadOrCreate(tempDir.resolve("tls"));
        Vertx vertx = Vertx.vertx();
        NetServer server = vertx.createNetServer(new NetServerOptions().setSsl(true).setSni(true)
                .setKeyCertOptions(new PfxOptions().setPath(source.getValue("quarkus.tls.key-store.p12.path"))
                        .setPassword(source.getValue("quarkus.tls.key-store.p12.password"))));
        try {
            server.connectHandler(socket -> {}).listen(0, "127.0.0.1")
                    .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            checks.run(ca.certificate(), server.actualPort());
        } finally {
            server.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    private static void handshake(String host, X509Certificate ca, int port) throws Exception {
        handshake(host, ca, port, true);
    }

    private static void handshake(String host, X509Certificate ca, int port, boolean sendSni) throws Exception {
        try (Socket plain = new Socket()) {
            plain.connect(new InetSocketAddress("127.0.0.1", port), 5000);
            try (SSLSocket client = (SSLSocket) TlsTrust.trusting(ca).getSocketFactory()
                    .createSocket(plain, host, port, false)) {
                client.setSoTimeout(5000);
                SSLParameters parameters = client.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                if (!sendSni) {
                    parameters.setServerNames(List.of());
                }
                client.setSSLParameters(parameters);
                client.startHandshake();
            }
        }
    }

    @FunctionalInterface
    private interface HandshakeChecks {
        void run(X509Certificate ca, int port) throws Exception;
    }
}
