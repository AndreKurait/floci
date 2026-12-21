package io.floci.aws.services.ecr.registry;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Every request a registry client makes carries the registry's credential when it has one, and none otherwise. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RegistryHttpClientAuthorizationTest {

    private HttpServer registry;
    private final List<String> received = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startRegistry() throws IOException {
        registry = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        registry.createContext("/", exchange -> {
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            received.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + " "
                    + (authorization == null ? "-" : authorization));
            byte[] body = exchange.getRequestURI().getPath().endsWith("/_catalog")
                    ? "{\"repositories\":[]}".getBytes(StandardCharsets.UTF_8)
                    : "{}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        registry.start();
    }

    @AfterEach
    void stopRegistry() {
        registry.stop(0);
    }

    @Test
    void everyRequestCarriesTheRegistrysCredential() throws Exception {
        RegistryHttpClient client = new RegistryHttpClient(baseUrl(), "Basic ZmxvY2k6YmFja2luZw==");

        assertTrue(client.ping());
        client.catalogStrict();

        assertEquals(List.of("GET /v2/ Basic ZmxvY2k6YmFja2luZw==", "GET /v2/_catalog Basic ZmxvY2k6YmFja2luZw=="),
                received);
    }

    @Test
    void aClientWithoutACredentialSendsNone() throws Exception {
        RegistryHttpClient client = new RegistryHttpClient(baseUrl());

        assertTrue(client.ping());
        client.catalogStrict();

        assertEquals(List.of("GET /v2/ -", "GET /v2/_catalog -"), received);
        assertTrue(client.authorization().isEmpty());
    }

    /** A registry that refuses the credential, as one holding an earlier run's would, is never taken as ready. */
    @Test
    void aRegistryThatRefusesTheCredentialIsNotReady() throws Exception {
        registry.removeContext("/");
        registry.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"registry\"");
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });

        assertFalse(new RegistryHttpClient(baseUrl(), "Basic ZmxvY2k6c3RhbGU=").ping());
        assertTrue(new RegistryHttpClient(baseUrl()).ping(), "a registry that answers is ready to a client without one");
    }

    /** A registry that takes the credential and refuses a request without it is ready. */
    @Test
    void aRegistryThatRefusesARequestWithoutTheCredentialIsReady() {
        registry.removeContext("/");
        registry.createContext("/", exchange -> {
            boolean credentialed = exchange.getRequestHeaders().getFirst("Authorization") != null;
            exchange.sendResponseHeaders(credentialed ? 200 : 401, -1);
            exchange.close();
        });

        assertTrue(new RegistryHttpClient(baseUrl(), "Basic ZmxvY2k6YmFja2luZw==").ready(Duration.ofSeconds(1)));
    }

    /**
     * One that answers a request without the credential, as an image that ignores the authentication settings would,
     * is never ready: the wait for it ends at once, rather than serving its storage to anyone who reaches it.
     */
    @Test
    void aRegistryThatAnswersWithoutTheCredentialIsNeverReady() {
        RegistryHttpClient client = new RegistryHttpClient(baseUrl(), "Basic ZmxvY2k6YmFja2luZw==");

        assertTrue(client.ping(), "it does take the credential");
        assertThrows(IllegalStateException.class, () -> client.ready(Duration.ofSeconds(1)));
    }

    /**
     * An upload session or catalog page the registry names on another host is refused, not asked with the
     * credential, and a redirect there is not followed: the other host hears nothing.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void theCredentialNeverGoesToAnotherHostARegistryReplyNames() throws Exception {
        HttpServer other = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.2"), 0), 0);
        List<String> heard = new CopyOnWriteArrayList<>();
        other.createContext("/", exchange -> {
            heard.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });
        other.start();
        try {
            String elsewhere = "http://127.0.0.2:" + other.getAddress().getPort();
            registry.removeContext("/");
            registry.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                if (path.endsWith("/blobs/uploads/")) {
                    exchange.getResponseHeaders().add("Location", elsewhere + "/v2/repo/blobs/uploads/s1");
                    exchange.sendResponseHeaders(202, -1);
                } else if (path.endsWith("/_catalog")) {
                    exchange.getResponseHeaders().add("Link", "<" + elsewhere + "/v2/_catalog?last=a&n=1>; rel=\"next\"");
                    byte[] body = "{\"repositories\":[\"a\"]}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                } else {
                    exchange.getResponseHeaders().add("Location", elsewhere + path);
                    exchange.sendResponseHeaders(307, -1);
                }
                exchange.close();
            });
            RegistryHttpClient client = new RegistryHttpClient(baseUrl(), "Basic ZmxvY2k6YmFja2luZw==");

            String location = client.startUpload("repo");
            assertTrue(location.startsWith(elsewhere), location);
            assertThrows(IOException.class, () -> client.patchUpload(location, new byte[] {1}, 0));
            assertThrows(IOException.class, () -> client.finishUpload(location, "sha256:" + "a".repeat(64)));
            client.cancelUpload(location);
            assertThrows(IOException.class, client::catalogStrict);
            assertThrows(IOException.class, () -> client.listTagsStrict("repo"));

            assertEquals(List.of(), heard);
        } finally {
            other.stop(0);
        }
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + registry.getAddress().getPort();
    }
}
