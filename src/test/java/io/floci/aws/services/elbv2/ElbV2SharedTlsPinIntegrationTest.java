package io.floci.aws.services.elbv2;

import io.floci.aws.config.SelfSignedTlsProfile;
import io.floci.aws.testing.ClientCertificates;
import io.floci.aws.testing.ClientCertificates.Identity;
import io.floci.aws.testutil.PlainHttp2;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.MutualAuthenticationAttributes;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TrustStore;

import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Load balancers sharing one TLS port, through real connections: which listener answers a connection pinned by its
 * server name, when a request on it names another load balancer (421 or the connection's own listener), and which
 * clients reach a verifying listener's target and what that target learns of their certificates.
 */
@QuarkusTest
@TestProfile(SelfSignedTlsProfile.class)
class ElbV2SharedTlsPinIntegrationTest extends ElbV2TlsListenerFixture {

    @ConfigProperty(name = "floci.tls.https-port")
    int tlsPort;

    /** The requests that reached the second load balancer's target. */
    private final AtomicInteger hitsB = new AtomicInteger();

    @Override
    int port() {
        return tlsPort;
    }

    /** Case 1: a connection for one balancer's own name, then another balancer's own name: 421. */
    @Test
    void aReusedHttp2ConnectionAnswersAnotherLoadBalancersOwnNameWith421() throws Exception {
        Balancer first = balancer("pin", "A", null);
        Balancer second = balancer("pin", "B", null);
        assertEquals(200, request(first.host(), first.host()).status());
        assertMisdirected(first.host(), second.host(),
                "a reused connection must not answer for another load balancer's own name");
        assertEquals(200, request(second.host(), second.host()).status(),
                "one host on its own connection stays served");
    }

    /**
     * Case 2: a connection for a balancer's own name, then an alias of another balancer outside the endpoint suffixes:
     * the connection's listener answers, since the client addressed its own balancer and sent another Host.
     */
    @Test
    void aConnectionOpenedByALoadBalancersOwnNameKeepsItsListenerForAnAliasOfAnother() throws Exception {
        Balancer green = balancer("own", "A", null);
        balancer("own", "B", "ownb.example.test");
        PlainHttp2.Answer answer = request(green.host(), "www.ownb.example.test");
        assertEquals(200, answer.status(), "the connection's listener answers an alias of another balancer");
        assertEquals("A", answer.headers().get("x-served-by"));
    }

    /** Case 3: a connection for an alias outside the endpoint suffixes, then another balancer's own name: 421. */
    @Test
    void aConnectionOpenedForAnAliasIsMisdirectedToAnotherBalancersOwnName() throws Exception {
        balancer("via", "A", "viaa.example.test");
        Balancer second = balancer("via", "B", null);
        PlainHttp2.Answer own = request("www.viaa.example.test", "www.viaa.example.test");
        assertEquals(200, own.status(), "an alias outside the endpoint suffixes routes by its certificate");
        assertEquals("A", own.headers().get("x-served-by"));
        assertMisdirected("www.viaa.example.test", second.host(),
                "a connection for an alias must not answer for another balancer's own name");
    }

    /** Case 4: a connection for an alias of one balancer, then an alias of another: 421. */
    @Test
    void aConnectionOpenedForAnAliasIsMisdirectedToAnotherBalancersAlias() throws Exception {
        balancer("alb", "A", "alba.example.test");
        balancer("alb", "B", "albb.example.test");
        assertEquals("A", request("www.alba.example.test", "www.alba.example.test").headers().get("x-served-by"));
        assertMisdirected("www.alba.example.test", "www.albb.example.test",
                "an alias of another balancer, on a connection for an alias, is misdirected");
    }

    @Test
    void aVerifyingListenerNamedOnAnOpenConnectionIsRefusedOverHttp11AndHttp2() throws Exception {
        TrustStore store = trustStore("mtlst", root.pem());
        Balancer verifying = balancer("mtls", "B", null, verify(store),
                ClientCertificates.client("CN=probe", root).sign());
        Balancer open = balancer("mtls", "A", null);
        int before = hitsB.get();
        try (SSLSocket socket = open.connect(open.context())) {
            String own = raw(socket, open.host());
            assertTrue(own.startsWith("HTTP/1.1 200") && own.endsWith("served-by=A"), own);
            String named = raw(socket, verifying.host());
            assertFalse(named.contains("served-by=B"), "keep-alive, another host: " + named);
        }
        try (SSLSocket fresh = open.connect(open.context())) {
            String named = raw(fresh, verifying.host());
            assertFalse(named.contains("served-by=B"), "fresh connection, another host: " + named);
        }
        assertNotEquals("B", request(open.host(), verifying.host()).headers().get("x-served-by"),
                "the verifying listener's rules must not answer over HTTP/2");
        assertEquals(before, hitsB.get(), "nothing reached the verifying listener's target");
    }

    /** An HTTP/2 request for {@code host} on a connection opened for the name {@code sni}. */
    private PlainHttp2.Answer request(String sni, String host) throws Exception {
        return PlainHttp2.getOverTls(tlsPort, sni, host, "/");
    }

    private void assertMisdirected(String sni, String host, String message) throws Exception {
        int before = hitsB.get();
        assertEquals(421, request(sni, host).status(), message);
        assertEquals(before, hitsB.get(), "the other balancer's target was not reached");
    }

    private Balancer balancer(String tag, String target, String domain) throws Exception {
        return balancer(tag, target, domain, null);
    }

    /**
     * A load balancer that serves {@code target} already, to {@code clients} where its listener verifies them. Without
     * a domain its certificate names an alias of its own DNS name, a name that is not the balancer's own, as a
     * browser's reused connection is opened for. With a domain it names the wildcard below it, a name outside the
     * endpoint suffixes that the proxy routes by certificate.
     */
    private Balancer balancer(String tag, String target, String domain, MutualAuthenticationAttributes mutual,
                              Identity... clients) throws Exception {
        String name = tag + target.toLowerCase(Locale.ROOT);
        LoadBalancer created = loadBalancer(name);
        Balancer balancer = balancer(created, List.of(domain == null ? "alias." + created.dnsName() : "*." + domain));
        listener(balancer, mutual, targetGroup(name + "-targets", request -> {
            if ("B".equals(target)) {
                hitsB.incrementAndGet();
            }
            request.response().putHeader("X-Served-By", target).end("served-by-" + target);
        }));
        awaitServed(balancer, balancer.context(clients));
        return balancer;
    }

    /** One HTTP/1.1 request on the connection: the status line, or EOF when the server closed it. */
    private static String raw(SSLSocket socket, String host) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(("GET / HTTP/1.1\r\nHost: " + host + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        InputStream in = socket.getInputStream();
        StringBuilder head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            int next = in.read();
            if (next < 0) {
                return "EOF";
            }
            head.append((char) next);
        }
        int length = 0;
        String served = "none";
        for (String line : head.toString().split("\r\n")) {
            String lower = line.toLowerCase(Locale.ROOT);
            if (lower.startsWith("content-length:")) {
                length = Integer.parseInt(line.substring(15).trim());
            }
            if (lower.startsWith("x-served-by:")) {
                served = line.substring(12).trim();
            }
        }
        in.readNBytes(length);
        return head.toString().split("\r\n")[0] + " served-by=" + served;
    }
}
