package io.floci.aws.services.kms;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.tls.TlsCertificateGenerator;
import io.floci.aws.core.common.tls.TlsKeyAlgorithm;
import io.floci.aws.testing.ParallelLocks;
import org.apache.hc.client5.http.DnsResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * What the call to an external key store proxy does with an answer that would lead it on, beside
 * {@link XksProxyClientTest}: a redirect is read as the answer it is and never followed, and an answer longer than
 * the bound is refused even when what it holds would pass for a health status.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class XksProxyAnswerTest {

    private static final String HOST = "xks.test";
    private static final String HEALTHY = """
            {"xksProxyFleetSize":2,"xksProxyVendor":"Example","xksProxyModel":"Proxy 1","ekmVendor":"Example",
             "ekmFleetDetails":[{"id":"hsm-1","model":"HSM 1","healthStatus":"ACTIVE"}]}""";

    @TempDir
    Path tlsDir;

    private HttpsServer server;
    private XksProxyClient client;
    private final List<String> requested = new ArrayList<>();

    @BeforeEach
    void startProxy() throws Exception {
        FlociCertificateAuthority ca = FlociCertificateAuthority.loadOrCreate(tlsDir);
        TlsCertificateGenerator.GeneratedCertificate issued = ca.issueServerCertificate(HOST, List.of(HOST),
                TlsKeyAlgorithm.RSA_2048, null);
        server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(ca.serverSslContext(
                Pem.parseCertificate(issued.certificatePem()), Pem.parsePrivateKey(issued.privateKeyPem()))));
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        trust.setCertificateEntry("floci-ca", ca.certificate());
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        SSLContext trusting = SSLContext.getInstance("TLS");
        trusting.init(null, factory.getTrustManagers(), null);
        DnsResolver resolver = new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) {
                return new InetAddress[]{InetAddress.getLoopbackAddress()};
            }

            @Override
            public String resolveCanonicalHostname(String host) {
                return host;
            }
        };
        client = new XksProxyClient(resolver, List.of(HOST), trusting, Duration.ofSeconds(5));
    }

    @AfterEach
    void stopProxy() {
        client.close();
        server.stop(0);
    }

    /** Answers every request with {@code status}, {@code location} when given, and {@code body}. */
    private void answer(String path, int status, String location, byte[] body) {
        server.createContext(path, exchange -> {
            exchange.getRequestBody().readAllBytes();
            synchronized (requested) {
                requested.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath());
            }
            if (location != null) {
                exchange.getResponseHeaders().add("Location", location);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
    }

    private String check() {
        return client.checkHealth("https://" + HOST + ":" + server.getAddress().getPort(), "/kms/xks/v1",
                "us-east-1", XksTestFixtures.CREDENTIAL, "request-1", "ConnectCustomKeyStore");
    }

    @ParameterizedTest
    @ValueSource(ints = {301, 302, 303, 307, 308})
    void aRedirectIsNotFollowed(int status) {
        answer("/kms/xks/v1/health", status, "/elsewhere", new byte[0]);
        answer("/elsewhere", 200, null, HEALTHY.getBytes(StandardCharsets.UTF_8));
        server.start();

        assertEquals(XksProxyClient.INVALID_RESPONSE, check());
        assertEquals(List.of("POST /kms/xks/v1/health"), requested);
    }

    /** The control: the answer the redirect points at is one the call would take for a healthy proxy. */
    @Test
    void theAnswerARedirectPointsAtWouldPassForHealthy() {
        answer("/kms/xks/v1/health", 200, null, HEALTHY.getBytes(StandardCharsets.UTF_8));
        server.start();

        assertNull(check());
    }

    @Test
    void anAnswerPastTheBoundIsRefusedThoughItWouldParse() {
        byte[] healthy = HEALTHY.getBytes(StandardCharsets.UTF_8);
        byte[] padded = Arrays.copyOf(healthy, XksProxyClient.MAX_RESPONSE_BYTES + 1);
        Arrays.fill(padded, healthy.length, padded.length, (byte) ' ');
        answer("/kms/xks/v1/health", 200, null, padded);
        server.start();

        assertEquals(XksProxyClient.INVALID_RESPONSE, check());
    }
}
