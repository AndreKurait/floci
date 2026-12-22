package io.floci.aws.services.floci.duck;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.SidecarHealthHelper;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The floci-duck container Floci starts answers {@code /query} and {@code /execute} for Floci alone: a request with
 * no token or with another one is refused with 401, while Floci's own request, with the token it started the
 * container with, is answered. The same unauthenticated request is answered by a floci-duck started with no token,
 * so the refusals are the token's and the first test fails should the managed container ever run without one.
 *
 * <p>Runs the pinned image through the real manager under {@link SidecarContainersProfile}'s resource namespace.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class FlociDuckTokenRefusalDockerNightlyIntegrationTest {

    private static final int DUCK_PORT = 3000;
    /** A statement floci-duck can answer without S3, sent the way Floci sends one. */
    private static final String QUERY = """
            {"sql":"SELECT 1 AS one","s3_endpoint":"http://127.0.0.1:9","allowed_statement_types":["SELECT"]}""";

    private final HttpClient http = HttpClient.newHttpClient();

    @Inject
    FlociDuckManager manager;

    @Inject
    FlociDuckClient duck;

    @Inject
    ContainerBuilder containerBuilder;

    @Inject
    ContainerLifecycleManager lifecycleManager;

    @Inject
    EmulatorConfig config;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @Test
    @Timeout(300)
    void onlyFlocisOwnRequestWithItsTokenIsAnswered() throws Exception {
        List<Map<String, Object>> rows = duck.query("SELECT 1 AS one", null);
        assertEquals(1, rows.size());
        assertEquals(1, ((Number) rows.get(0).get("one")).intValue());

        String url = manager.ensureReady();
        String token = manager.token().orElseThrow();
        for (String path : List.of("/query", "/execute")) {
            assertEquals(401, post(url + path, null), path + " with no token");
            assertEquals(401, post(url + path, "Bearer " + token + "x"), path + " with another token");
            assertEquals(401, post(url + path, "Basic " + token), path + " with the token but not as a bearer");
        }
        assertEquals(200, post(url + "/query", "Bearer " + token), "the same request with the token");
        assertEquals(200, get(url + "/health"), "/health stays open for the readiness check");

        String[] env = lifecycleManager.getDockerClient()
                .inspectContainerCmd(ContainerStorageHelper.dockerName(config, "duck"))
                .exec()
                .getConfig()
                .getEnv();
        assertTrue(Arrays.stream(env).anyMatch(entry -> entry.startsWith("FLOCI_DUCK_TOKEN=")
                        && entry.length() > "FLOCI_DUCK_TOKEN=".length()),
                "the managed container was started with a token");
    }

    /**
     * The control: the image, run with no token, answers the request the managed container refuses. It is open to
     * anyone who reaches it, so it runs on a bridge network of its own, which no other container is on, published on
     * the loopback address only; it and its network are removed when the test ends.
     */
    @Test
    @Timeout(300)
    void aFlociDuckWithNoTokenAnswersTheRequestTheManagedOneRefuses() throws Exception {
        String network = ContainerStorageHelper.dockerName(config, "duck-no-token-network");
        DockerClient docker = lifecycleManager.getDockerClient();
        String networkId = docker.createNetworkCmd().withName(network).withDriver("bridge").exec().getId();
        try {
            ContainerSpec spec = containerBuilder.newContainer(config.services().duck().defaultImage())
                    .withName(ContainerStorageHelper.dockerName(config, "duck-no-token"))
                    .withInit()
                    .withNetworkMode(network)
                    .withLoopbackPortBinding(DUCK_PORT, 0)
                    .withLogRotation()
                    .build();
            ContainerInfo info = lifecycleManager.createAndStart(spec);
            try {
                String url = "http://" + info.getEndpoint(DUCK_PORT);
                SidecarHealthHelper.waitForHealth(url, "/health");

                assertEquals(200, post(url + "/query", null), "a floci-duck with no token answers anyone");
            } finally {
                lifecycleManager.stopAndRemoveStrict(info.containerId(), null);
            }
        } finally {
            docker.removeNetworkCmd(networkId).exec();
        }
    }

    /** The status of a {@code POST} of {@link #QUERY} to {@code url}, with {@code authorization} when it is set. */
    private int post(String url, String authorization) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(QUERY));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private int get(String url) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.discarding())
                .statusCode();
    }
}
