package io.floci.aws.services.elasticache.proxy;

import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.memorydb.proxy.MemoryDbAuthProxy;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * AWS's restricted commands are refused to every session of an ElastiCache cache with no users and of an
 * open-access MemoryDB cluster, against a real Valkey, while ordinary commands work. Before the first such session
 * the backend's own default user answers them: the open path a session ran on before.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class OpenAccessRestrictedCommandsIntegrationTest {

    @TempDir
    static Path directory;

    private final List<String> containers = new ArrayList<>();

    private String docker(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(arguments));
        Path output = Files.createTempFile(directory, "docker-", ".log");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        if (!process.waitFor(90, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("Docker command timed out");
        }
        String printed = Files.readString(output).trim();
        assertEquals(0, process.exitValue(), printed);
        return printed;
    }

    /** A fresh Valkey run as Floci runs a backend, its port published on loopback; returns its name. */
    private String startBackend() throws Exception {
        String name = "floci-restricted-test-" + UUID.randomUUID();
        docker("run", "--detach", "--name", name, "--publish", "127.0.0.1::6379", "valkey/valkey:8",
                "valkey-server", "--protected-mode", "no", "--save", "", "--appendonly", "no");
        containers.add(name);
        await().atMost(20, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals("PONG", docker("exec", name, "valkey-cli", "PING")));
        // The open path: the backend's own default user may run the commands AWS restricts.
        assertEquals("OK", docker("exec", name, "valkey-cli", "REPLICAOF", "NO", "ONE"));
        assertTrue(docker("exec", name, "valkey-cli", "CONFIG", "GET", "maxmemory").startsWith("maxmemory"));
        return name;
    }

    private int portOf(String name) throws Exception {
        return Integer.parseInt(docker("inspect", "--format",
                "{{(index (index .NetworkSettings.Ports \"6379/tcp\") 0).HostPort}}", name));
    }

    /** The backend's own default user is off once a session ran: valkey-cli in its container, unauthenticated. */
    private void assertDefaultUserOff(String name) throws Exception {
        assertTrue(docker("exec", name, "valkey-cli", "PING").startsWith("NOAUTH"),
                "the backend's own unrestricted default user must be off");
    }

    @BeforeAll
    void requireDocker() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker is required for actual Valkey ACLs");
    }

    @AfterAll
    void removeBackends() throws Exception {
        for (String name : containers) {
            docker("rm", "--force", name);
        }
    }

    @Test
    void aCacheWithNoUsersRefusesTheRestrictedCommandsToItsSessions() throws Exception {
        String backend = startBackend();
        ElastiCacheAuthProxy proxy = new ElastiCacheAuthProxy("open-cache", AuthMode.NO_AUTH, "127.0.0.1",
                portOf(backend), (username, password) -> false, mock(SigV4Validator.class));
        proxy.start(0);
        try {
            assertRestricted(proxy.localPort());
        } finally {
            proxy.stop();
        }
        assertDefaultUserOff(backend);
    }

    @Test
    void anOpenAccessClusterRefusesTheRestrictedCommandsToItsSessions() throws Exception {
        String backend = startBackend();
        // As its base class, whose package this test shares: the proxy's port is not part of MemoryDB's own API.
        AbstractRedisAuthProxy proxy = new MemoryDbAuthProxy("open-cluster", false, "127.0.0.1", portOf(backend),
                (username, secret) -> true);
        proxy.start(0);
        try {
            assertRestricted(proxy.localPort());
        } finally {
            proxy.stop();
        }
        assertDefaultUserOff(backend);
    }

    private static void assertRestricted(int proxyPort) throws Exception {
        try (Socket session = new Socket("127.0.0.1", proxyPort)) {
            session.setSoTimeout(5000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(session.getInputStream(),
                    StandardCharsets.UTF_8));
            assertEquals("+PONG", command(session, reader, "PING"));
            assertEquals("+OK", command(session, reader, "SET", "key", "value"));
            assertEquals("$5", command(session, reader, "GET", "key"));
            assertEquals("value", reader.readLine());
            for (String[] restricted : List.of(
                    new String[] {"REPLICAOF", "172.17.0.1", "6379"},
                    new String[] {"SLAVEOF", "172.17.0.1", "6379"},
                    new String[] {"MIGRATE", "172.17.0.1", "6379", "key", "0", "1000"},
                    new String[] {"CONFIG", "SET", "maxmemory", "1"},
                    new String[] {"MODULE", "LIST"},
                    new String[] {"SYNC"},
                    new String[] {"ACL", "SETUSER", "default", "on", "nopass", "+@all"})) {
                String reply = command(session, reader, restricted);
                assertTrue(reply.startsWith("-NOPERM"), String.join(" ", restricted) + " answered " + reply);
            }
            assertEquals("+PONG", command(session, reader, "PING"));
        }
    }

    private static String command(Socket socket, BufferedReader reader, String... values) throws Exception {
        StringBuilder request = new StringBuilder("*" + values.length + "\r\n");
        for (String value : values) {
            request.append('$').append(value.getBytes(StandardCharsets.UTF_8).length).append("\r\n")
                    .append(value).append("\r\n");
        }
        socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        return reader.readLine();
    }
}
