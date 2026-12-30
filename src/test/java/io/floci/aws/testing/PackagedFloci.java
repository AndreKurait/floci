package io.floci.aws.testing;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Network;
import org.awaitility.core.ConditionTimeoutException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Floci as a user runs it natively, for a check of what one run leaves to the next: a process of its own that starts
 * from what the one before it left on disk and in Docker. It is the packaged application, which
 * {@code ./mvnw package -DskipTests} makes, with its API on loopback, the default. In one process a restart could only
 * be imitated, with each listener closed by hand.
 */
public final class PackagedFloci implements AutoCloseable {

    private static final Path APPLICATION = Path.of("target", "quarkus-app", "quarkus-run.jar").toAbsolutePath();
    private static final Duration START = Duration.ofMinutes(1);

    private final HttpClient http = HttpClient.newHttpClient();
    private final Path directory;
    private final Path log;
    private final int port;
    private final String namespace;
    private final DockerClient docker;
    private Process process;

    /**
     * A Floci whose runs share {@code directory} and {@code port}; none runs yet. {@code name} begins the resource
     * namespace that every container, volume and network of theirs is named with.
     */
    public PackagedFloci(Path directory, String name, int port) throws InterruptedException {
        // Enabled, a check needs both: without either it fails rather than pass having run nothing.
        assertTrue(DockerAvailability.isAvailable(), "the nightly check needs a Docker daemon");
        assertTrue(Files.isRegularFile(APPLICATION), "the nightly check runs " + APPLICATION
                + ", which ./mvnw package -DskipTests makes");
        this.directory = directory;
        this.log = directory.resolve("floci.log");
        this.port = port;
        this.namespace = name + "-" + UUID.randomUUID().toString().substring(0, 8);
        this.docker = TestDockerClients.local();
    }

    /**
     * Starts Floci on what the one before it stored, with {@code settings} beside those of every run. Of a setting
     * given twice, the later one counts.
     */
    public void start(String storageMode, List<String> settings) {
        List<String> words = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED",
                "-Dfloci.port=" + port,
                "-Dfloci.storage.mode=" + storageMode,
                "-Dfloci.storage.persistent-path=" + directory.resolve("data"),
                "-Dfloci.docker.resource-namespace=" + namespace));
        words.addAll(settings);
        words.addAll(List.of("-jar", APPLICATION.toString()));
        ProcessBuilder command = new ProcessBuilder(words)
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        // What the check does not set keeps its default, whatever the test run's own environment says.
        command.environment().keySet().removeIf(name -> name.startsWith("FLOCI_") || name.startsWith("QUARKUS_"));
        try {
            process = command.start();
        } catch (IOException e) {
            throw new IllegalStateException("Floci could not be started", e);
        }
        HttpRequest health = HttpRequest.newBuilder(endpoint().resolve("/_floci/health"))
                .timeout(Duration.ofSeconds(5)).build();
        awaitOrLog("Floci to answer its health check", START, () -> !process.isAlive()
                || http.send(health, HttpResponse.BodyHandlers.discarding()).statusCode() == 200);
        assertTrue(process.isAlive(), () -> "Floci ended as it started" + newestLogLines());
    }

    /** Starts Floci in memory with the records that the run before it stored as its seed files. */
    public void startSeededInMemory(List<String> settings) {
        List<String> seeded = new ArrayList<>(List.of("-Dfloci.storage.memory.load-on-start=true"));
        seeded.addAll(settings);
        start("memory", seeded);
    }

    /** Resets the state of the running Floci. */
    public void reset() throws IOException, InterruptedException {
        HttpRequest reset = HttpRequest.newBuilder(endpoint().resolve("/_floci/state/reset"))
                .POST(HttpRequest.BodyPublishers.noBody()).timeout(Duration.ofMinutes(2)).build();
        HttpResponse<String> answer = http.send(reset, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, answer.statusCode(), () -> answer.body() + newestLogLines());
    }

    /** Has Floci end as Ctrl+C does, and waits for it. */
    public void stop() throws InterruptedException {
        process.destroy();
        assertTrue(process.waitFor(90, TimeUnit.SECONDS), () -> "Floci did not stop" + newestLogLines());
    }

    public void kill() throws InterruptedException {
        process.destroyForcibly().waitFor();
    }

    public URI endpoint() {
        return URI.create("http://127.0.0.1:" + port);
    }

    public DockerClient docker() {
        return docker;
    }

    public String namespace() {
        return namespace;
    }

    /** What every run so far wrote to its log. */
    public String log() throws IOException {
        return Files.readString(log);
    }

    /** Waits for {@code condition}, an exception being a no, and fails with Floci's newest log lines. */
    public void awaitOrLog(String what, Duration atMost, Callable<Boolean> condition) {
        try {
            await(what).atMost(atMost).pollInterval(Duration.ofSeconds(1)).ignoreExceptions().until(condition);
        } catch (ConditionTimeoutException e) {
            throw new AssertionError(e.getMessage() + newestLogLines(), e);
        }
    }

    private String newestLogLines() {
        try {
            List<String> lines = Files.readAllLines(log);
            return "\nFloci's newest log lines:\n"
                    + String.join("\n", lines.subList(Math.max(0, lines.size() - 80), lines.size()));
        } catch (IOException e) {
            return "\nFloci's log could not be read: " + e.getMessage();
        }
    }

    /** Kills Floci if it runs, and removes what any of its runs left in Docker. */
    @Override
    public void close() throws IOException, InterruptedException {
        try (docker) {
            if (process != null) {
                kill();
            }
            for (Container container : docker.listContainersCmd().withShowAll(true)
                    .withNameFilter(List.of(namespace)).exec()) {
                removeUnlessGone(() -> docker.removeContainerCmd(container.getId()).withForce(true)
                        .withRemoveVolumes(true).exec());
            }
            for (InspectVolumeResponse volume : docker.listVolumesCmd().exec().getVolumes()) {
                if (volume.getName().contains(namespace)) {
                    removeUnlessGone(() -> docker.removeVolumeCmd(volume.getName()).exec());
                }
            }
            for (Network network : docker.listNetworksCmd().exec()) {
                if (network.getName().contains(namespace)) {
                    removeUnlessGone(() -> docker.removeNetworkCmd(network.getId()).exec());
                }
            }
        }
    }

    private static void removeUnlessGone(Runnable removal) {
        try {
            removal.run();
        } catch (NotFoundException expected) {
            // Removed meanwhile.
        }
    }
}
