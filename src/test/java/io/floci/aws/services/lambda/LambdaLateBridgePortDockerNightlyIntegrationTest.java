package io.floci.aws.services.lambda;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.LocallyBuiltHelperImage;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.DockerRemoval;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * A function whose port of the Docker bridge forwards 300 ms late, as on a host that starts many containers at once,
 * answers with its first container. Its first ARP request is lost, and the runtime's client gives up after a second,
 * just before Linux would repeat it. Since version 28 Docker waits for the port, so there is nothing to try there:
 * Floci leaves Linux's own times alone, and only this test would close the port.
 */
@QuarkusTest
@TestProfile(LambdaLateBridgePortDockerNightlyIntegrationTest.OwnNetwork.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class LambdaLateBridgePortDockerNightlyIntegrationTest {

    /** The process's number, the same in the test's class loader and in the application's. */
    private static final String BRIDGE = "late" + ProcessHandle.current().pid();
    private static final String NETWORK = "floci-" + BRIDGE;
    private static final String FUNCTION = "late-port";
    private static final String HELPER_IMAGE = "floci/network-helper:local";
    /** Keeps the first port of the bridge $0 from forwarding, from the moment it could until 300 ms later. */
    private static final String LATE_PORT = """
            echo ready
            until port=$(ls /sys/class/net/$0/brif | grep .); do :; done
            until bridge link set dev $port state 1 2>/dev/null; do :; done
            sleep 0.3
            bridge link set dev $port state 3
            """;

    public static final class OwnNetwork implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.lambda.docker-network", NETWORK);
        }
    }

    @Inject
    DockerClient docker;

    @Inject
    ContainerBuilder containerBuilder;

    @Test
    void aFunctionWhoseBridgePortForwardsLateAnswersWithItsFirstContainer() {
        DockerAvailability.assumeLinuxDocker(docker);
        assumeFalse(DockerAvailability.isDocker28OrLater(docker), "This Docker waits for the port of the bridge");
        LocallyBuiltHelperImage.ensureBuilt(docker, containerBuilder, HELPER_IMAGE, HELPER_IMAGE,
                "/docker/network-helper.Dockerfile");
        String network = docker.createNetworkCmd().withName(NETWORK)
                .withOptions(Map.of("com.docker.network.bridge.name", BRIDGE)).exec().getId();
        String latePort = docker.createContainerCmd(HELPER_IMAGE).withCmd("sh", "-c", LATE_PORT, BRIDGE)
                .withHostConfig(HostConfig.newHostConfig().withNetworkMode("host").withPrivileged(true)).exec().getId();
        try {
            docker.startContainerCmd(latePort).exec();
            await().atMost(Duration.ofSeconds(30)).until(() -> output(latePort).contains("ready"));
            given()
                .contentType("application/json")
                .body("""
                    {"FunctionName": "%s", "Runtime": "nodejs20.x", "Role": "arn:aws:iam::000000000000:role/lambda-role",
                     "Handler": "index.handler", "Timeout": 20, "Code": {"ZipFile": "%s"}}
                    """.formatted(FUNCTION, LambdaCodeFixtures.nodeJsZipBase64("exports.handler = async () => 'ok';")))
            .when()
                .post("/2015-03-31/functions")
            .then()
                .statusCode(201);

            given()
                .body("{}")
            .when()
                .post("/2015-03-31/functions/" + FUNCTION + "/invocations")
            .then()
                .statusCode(200)
                .body(equalTo("\"ok\""));

            // Each container of a function has a log stream of its own.
            given()
                .contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "Logs_20140328.DescribeLogStreams")
                .body("{\"logGroupName\": \"/aws/lambda/" + FUNCTION + "\"}")
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body("logStreams", hasSize(1));
        } finally {
            given().when().delete("/2015-03-31/functions/" + FUNCTION);
            DockerRemoval.ofContainers(docker, List.of(latePort)).close();
            await().atMost(Duration.ofSeconds(30)).ignoreExceptions().untilAsserted(() ->
                    docker.removeNetworkCmd(network).exec());
        }
    }

    private String output(String container) throws InterruptedException {
        StringBuilder text = new StringBuilder();
        docker.logContainerCmd(container).withStdOut(true).withStdErr(true)
                .exec(new ResultCallback.Adapter<Frame>() {
                    @Override
                    public void onNext(Frame frame) {
                        text.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                    }
                }).awaitCompletion(5, TimeUnit.SECONDS);
        return text.toString();
    }
}
