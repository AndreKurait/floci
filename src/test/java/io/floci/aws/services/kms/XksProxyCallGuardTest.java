package io.floci.aws.services.kms;

import io.floci.aws.testing.ParallelLocks;
import org.apache.hc.client5.http.DnsResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the call to an external key store proxy never dials, beside {@link XksProxyClientTest}: a listener stands on
 * loopback, and each case names a host that would reach it, or would reach a metadata address beside it, were the
 * guard to let the call through. The call is refused {@code XKS_PROXY_NOT_REACHABLE} and the listener is never
 * connected to.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class XksProxyCallGuardTest {

    private static final String HOST = "xks.test";
    private static final String PATH = "/kms/xks/v1";
    /** An address the guard lets through; no case reaches the point of dialling it. */
    private static final String PUBLIC = "93.184.216.34";
    private static final String METADATA = "169.254.169.254";

    private ServerSocket listener;
    private final List<String> lookups = new ArrayList<>();
    private final List<XksProxyClient> clients = new ArrayList<>();

    @BeforeEach
    void listen() throws IOException {
        listener = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
        listener.setSoTimeout(200);
    }

    @AfterEach
    void close() throws IOException {
        clients.forEach(XksProxyClient::close);
        listener.close();
    }

    /** A client whose every lookup is answered {@code addresses}, as a resolver an attacker's name points would. */
    private XksProxyClient client(List<String> allowedPrivateProxyHosts, String... addresses) {
        DnsResolver resolver = new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                synchronized (lookups) {
                    lookups.add(host);
                }
                InetAddress[] answer = new InetAddress[addresses.length];
                for (int i = 0; i < addresses.length; i++) {
                    answer[i] = InetAddress.getByName(addresses[i]);
                }
                return answer;
            }

            @Override
            public String resolveCanonicalHostname(String host) {
                return host;
            }
        };
        XksProxyClient client = new XksProxyClient(resolver, allowedPrivateProxyHosts, null, Duration.ofSeconds(2));
        clients.add(client);
        return client;
    }

    private String check(XksProxyClient client, String host) {
        return client.checkHealth("https://" + host + ":" + listener.getLocalPort(), PATH, "us-east-1",
                XksTestFixtures.CREDENTIAL, "request-1", "ConnectCustomKeyStore");
    }

    private void assertNothingDialled() throws IOException {
        try (Socket dialled = listener.accept()) {
            throw new AssertionError("the listener was connected to from " + dialled.getRemoteSocketAddress());
        } catch (SocketTimeoutException expected) {
            // No connection reached the listener.
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.1", "2130706433", "0177.0.0.1"})
    void aNumericSpellingOfLoopbackIsNeitherLookedUpNorDialled(String host) throws IOException {
        XksProxyClient client = client(List.of(), "127.0.0.1");

        assertEquals(XksProxyClient.NOT_REACHABLE, check(client, host));
        assertEquals(List.of(), lookups);
        assertNothingDialled();
    }

    /** A hexadecimal spelling has letters, so it reads as a name: whatever a resolver makes of it is still checked. */
    @Test
    void aHexadecimalSpellingOfLoopbackIsNotDialled() throws IOException {
        XksProxyClient client = client(List.of(), "127.0.0.1");

        assertEquals(XksProxyClient.NOT_REACHABLE, check(client, "0x7f.0.0.1"));
        assertNothingDialled();
    }

    @Test
    void aHostWithAPublicAndAPrivateAddressIsRefusedWhicheverComesFirst() throws IOException {
        assertEquals(XksProxyClient.NOT_REACHABLE, check(client(List.of(), "127.0.0.1", PUBLIC), HOST));
        assertEquals(XksProxyClient.NOT_REACHABLE, check(client(List.of(), PUBLIC, "127.0.0.1"), HOST));
        assertEquals(List.of(HOST, HOST), lookups);
        assertNothingDialled();
    }

    @Test
    void anIpv4MappedLoopbackAddressIsRefused() throws IOException {
        assertEquals(XksProxyClient.NOT_REACHABLE, check(client(List.of(), "::ffff:127.0.0.1"), HOST));
        assertNothingDialled();
    }

    /** A listed host may sit at a private address; an answer that also names a metadata address is refused whole. */
    @ParameterizedTest
    @ValueSource(strings = {METADATA, "::ffff:" + METADATA, "fd00:ec2::254", "fe80::1"})
    void aListedHostIsNotCalledWhenAnAddressOfItsIsAMetadataOne(String metadata) throws IOException {
        assertEquals(XksProxyClient.NOT_REACHABLE, check(client(List.of(HOST), "127.0.0.1", metadata), HOST));
        assertEquals(XksProxyClient.NOT_REACHABLE, check(client(List.of(HOST), metadata, "127.0.0.1"), HOST));
        assertNothingDialled();
    }

    /** A literal is refused as a literal, before any list is read: a name is what an endpoint gives on AWS. */
    @Test
    void anAddressLiteralIsNotCalledEvenWhenItIsListed() throws IOException {
        XksProxyClient client = client(List.of("127.0.0.1"), "127.0.0.1");

        assertEquals(XksProxyClient.NOT_REACHABLE, check(client, "127.0.0.1"));
        assertEquals(List.of(), lookups);
        assertNothingDialled();
    }

    /** The control for the cases above: the listed host alone at loopback is dialled, so the listener can tell. */
    @Test
    void aListedHostAtLoopbackIsDialled() throws Exception {
        XksProxyClient client = client(List.of(HOST), "127.0.0.1");
        listener.setSoTimeout(5000);
        AtomicBoolean dialled = new AtomicBoolean();
        Thread hangUp = new Thread(() -> {
            try (Socket accepted = listener.accept()) {
                dialled.set(accepted.isConnected());
            } catch (IOException e) {
                // Nothing dialled: the assertion below says so.
            }
        });
        hangUp.setDaemon(true);
        hangUp.start();

        String code = check(client, HOST);
        hangUp.join(5000);

        assertTrue(dialled.get(), "the listed host at loopback was not dialled");
        // The listener speaks no TLS and hangs up: one of the codes of a proxy reached and found wanting.
        assertTrue(List.of(XksProxyClient.INVALID_TLS_CONFIGURATION, XksProxyClient.NOT_REACHABLE).contains(code),
                code);
    }
}
