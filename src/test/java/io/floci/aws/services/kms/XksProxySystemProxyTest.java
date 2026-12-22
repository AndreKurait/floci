package io.floci.aws.services.kms;

import io.floci.aws.testing.ParallelLocks;
import org.apache.hc.client5.http.DnsResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The call to an external key store proxy goes to the proxy's own addresses, the ones the guard checked, whatever
 * HTTPS proxy the JVM's properties name. Isolated, as the properties are the JVM's.
 */
@Isolated
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class XksProxySystemProxyTest {

    private static final String HOST = "xks.test";

    @Test
    void aSystemHttpsProxyIsNotUsed() throws Exception {
        String proxyHost = System.getProperty("https.proxyHost");
        String proxyPort = System.getProperty("https.proxyPort");
        try (ServerSocket origin = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
             ServerSocket systemProxy = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            AtomicInteger atOrigin = accepts(origin);
            AtomicInteger atSystemProxy = accepts(systemProxy);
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
            System.setProperty("https.proxyHost", "localhost");
            System.setProperty("https.proxyPort", String.valueOf(systemProxy.getLocalPort()));
            XksProxyClient client = new XksProxyClient(resolver, List.of(HOST, "localhost"), null,
                    Duration.ofSeconds(2));
            try {
                client.checkHealth("https://" + HOST + ":" + origin.getLocalPort(), "/kms/xks/v1", "us-east-1",
                        XksTestFixtures.CREDENTIAL, "request-1", "ConnectCustomKeyStore");
            } finally {
                client.close();
            }
            Thread.sleep(300);

            assertEquals(1, atOrigin.get(), "connections to the proxy the store names");
            assertEquals(0, atSystemProxy.get(), "connections to the JVM's HTTPS proxy");
        } finally {
            restore("https.proxyHost", proxyHost);
            restore("https.proxyPort", proxyPort);
        }
    }

    /** Counts the connections {@code listener} takes, hanging each up, until it is closed. */
    private static AtomicInteger accepts(ServerSocket listener) throws IOException {
        AtomicInteger count = new AtomicInteger();
        listener.setSoTimeout(100);
        Thread thread = new Thread(() -> {
            while (!listener.isClosed()) {
                try (Socket accepted = listener.accept()) {
                    if (accepted.isConnected()) {
                        count.incrementAndGet();
                    }
                } catch (SocketTimeoutException e) {
                    // Nothing yet.
                } catch (IOException e) {
                    return;
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
        return count;
    }

    private static void restore(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }
}
