package io.floci.aws.services.neptune.container;

import io.floci.aws.services.neptune.model.NeptuneDbType;
import io.floci.aws.testing.BoundedClose;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Session;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Neptune {@code neo4j} backend, started with the environment Floci gives it, refuses Cypher's {@code LOAD CSV}
 * from any address and from file URLs, and the address it was pointed at never sees a connection: a client cannot
 * make it reach another cluster's backend or the Docker host at its network's gateway. Neptune's openCypher has no
 * {@code LOAD CSV}. The negative control is the image with authentication off and nothing else, which fetches the
 * same URL.
 */
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@ResourceLock(ParallelLocks.PORTS)
class NeptuneNeo4jLoadCsvDockerNightlyIntegrationTest {

    private static final String IMAGE = "neo4j:5-community";

    @TempDir
    Path directory;

    private final List<String> containers = new ArrayList<>();
    private final AtomicInteger requests = new AtomicInteger();
    private ServerSocket listener;
    private String url;

    @BeforeEach
    void listenOnTheGateway() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker is required for a real Neo4j");
        // A listener of the host's own on Docker's default bridge gateway, the address a backend reaches the host at.
        String gateway = docker("network", "inspect", "--format", "{{(index .IPAM.Config 0).Gateway}}", "bridge");
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getByName(gateway), 0));
        url = "http://" + gateway + ":" + listener.getLocalPort() + "/rows.csv";
        Thread.ofVirtual().start(this::serveRows);
    }

    @AfterEach
    void removeContainers() throws Exception {
        if (listener != null) {
            listener.close();
        }
        for (String name : containers) {
            docker("rm", "--force", name);
        }
    }

    @Test
    void theImageAloneFetchesTheUrl() throws Exception {
        try (Driver driver = neo4j(List.of("NEO4J_AUTH=none")); Session session = driver.session()) {
            assertEquals(2, session.run("LOAD CSV FROM $url AS row RETURN count(row) AS rows",
                    Map.of("url", url)).single().get("rows").asInt());
        }
        assertTrue(requests.get() > 0, "the negative control: the backend reached the listener");
    }

    @Test
    void flocisBackendRefusesLoadCsvFromAnyAddressAndFromFiles() throws Exception {
        try (Driver driver = neo4j(NeptuneContainerManager.backendEnv(NeptuneDbType.NEO4J));
                Session session = driver.session()) {
            assertThrows(RuntimeException.class, () -> session.run(
                    "LOAD CSV FROM $url AS row RETURN count(row)", Map.of("url", url)).consume());
            assertThrows(RuntimeException.class, () -> session.run(
                    "LOAD CSV FROM 'file:///etc/passwd' AS row RETURN count(row)").consume());
            assertEquals(1, session.run("RETURN 1 AS one").single().get("one").asInt(), "ordinary Cypher still works");
        }
        TimeUnit.SECONDS.sleep(2);
        assertEquals(0, requests.get(), "the backend must not have reached the listener");
    }

    /** A Neo4j started with {@code env}, its Bolt port published on loopback, once it answers. */
    private Driver neo4j(List<String> env) throws Exception {
        String name = "floci-neo4j-load-csv-" + UUID.randomUUID();
        List<String> run = new ArrayList<>(List.of("run", "--detach", "--name", name, "--publish", "127.0.0.1::7687"));
        for (String variable : env) {
            run.addAll(List.of("--env", variable));
        }
        run.add(IMAGE);
        docker(run.toArray(String[]::new));
        containers.add(name);
        int port = Integer.parseInt(docker("inspect", "--format",
                "{{(index (index .NetworkSettings.Ports \"7687/tcp\") 0).HostPort}}", name));
        Driver driver = BoundedClose.driver("bolt://127.0.0.1:" + port, AuthTokens.none());
        await("Neo4j to answer").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(1))
                .ignoreExceptions().until(() -> {
                    driver.verifyConnectivity();
                    return true;
                });
        return driver;
    }

    private void serveRows() {
        while (!listener.isClosed()) {
            try (Socket socket = listener.accept()) {
                requests.incrementAndGet();
                socket.setSoTimeout(5000);
                try {
                    socket.getInputStream().read(new byte[4096]);
                } catch (SocketTimeoutException ignored) {
                    // Answered anyway: the request line is enough to count.
                }
                byte[] body = "a\nb\n".getBytes(StandardCharsets.UTF_8);
                OutputStream out = socket.getOutputStream();
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/csv\r\nContent-Length: " + body.length
                        + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(body);
                out.flush();
            } catch (IOException closed) {
                return;
            }
        }
    }

    private String docker(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(arguments));
        Path output = Files.createTempFile(directory, "docker-", ".log");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        if (!process.waitFor(180, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("Docker command timed out");
        }
        String printed = Files.readString(output).trim();
        assertEquals(0, process.exitValue(), printed);
        return printed;
    }
}
