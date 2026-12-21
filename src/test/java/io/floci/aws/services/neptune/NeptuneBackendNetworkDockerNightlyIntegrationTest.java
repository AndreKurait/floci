package io.floci.aws.services.neptune;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.WaitContainerResultCallback;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.Ports;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.testing.DockerAvailability;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A cluster's Gremlin Server backend, which authenticates no one, is on Neptune's own backend network. The cluster
 * comes up, so Floci reaches the backend there; a container on Docker's default bridge, where Floci running natively
 * puts the workloads it launches, does not, while the same probe on the backend network does.
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("docker")
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class NeptuneBackendNetworkDockerNightlyIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20260516/us-east-1/neptune/aws4_request, "
                    + "SignedHeaders=content-type;host, Signature=test";
    private static final String CLUSTER = "it-neptune-backend-network";
    private static final int BACKEND_PORT = 8182;

    @Inject
    DockerClient dockerClient;

    @Inject
    BackendNetworks backendNetworks;

    @Inject
    ContainerDetector containerDetector;

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "0")
    int httpPort;

    @ConfigProperty(name = "floci.services.dsql.image")
    String probeImage;

    @BeforeAll
    void createCluster() throws InterruptedException {
        assumeTrue(DockerAvailability.isAvailable(), "Docker daemon must be available");
        // In a container the network is internal and publishes nothing; the nightly runner runs Floci natively.
        assumeFalse(containerDetector.isRunningInContainer(), "checks the native layout");
        // Available only once Floci's own probe of Gremlin Server answered: over the backend network.
        neptune("CreateDBCluster", Map.of("DBClusterIdentifier", CLUSTER, "Engine", "neptune"))
                .then().statusCode(200).body(containsString("available"));
    }

    @AfterAll
    void deleteCluster() {
        neptune("DeleteDBCluster", Map.of("DBClusterIdentifier", CLUSTER, "SkipFinalSnapshot", "true"));
    }

    private Response neptune(String action, Map<String, String> params) {
        return given().port(httpPort)
                .header("Authorization", AUTH_HEADER)
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", action)
                .formParams(params)
                .when().post("/");
    }

    @Test
    void theBackendIsOnNeptunesBackendNetworkAlone() {
        InspectContainerResponse backend = backend();
        String network = backendNetworks.networkName("neptune");

        assertEquals(List.of(network), List.copyOf(backend.getNetworkSettings().getNetworks().keySet()));
        Network inspected = dockerClient.inspectNetworkCmd().withNetworkId(network).exec();
        assertTrue(BackendNetworks.isBackendNetwork(inspected.getLabels()), String.valueOf(inspected.getLabels()));
        Ports.Binding[] published = backend.getNetworkSettings().getPorts().getBindings()
                .get(ExposedPort.tcp(BACKEND_PORT));
        assertEquals("127.0.0.1", published[0].getHostIp(), "Floci running natively publishes it on loopback alone");
    }

    @Test
    void aWorkloadOnTheDefaultBridgeCannotReachTheBackendButTheSameProbeOnItsNetworkCan() throws Exception {
        InspectContainerResponse backend = backend();
        String network = backendNetworks.networkName("neptune");
        String address = backend.getNetworkSettings().getNetworks().get(network).getIpAddress();
        String hostPort = backend.getNetworkSettings().getPorts().getBindings()
                .get(ExposedPort.tcp(BACKEND_PORT))[0].getHostPortSpec();
        String bridgeGateway = dockerClient.inspectNetworkCmd().withNetworkId("bridge").exec()
                .getIpam().getConfig().get(0).getGateway();

        assertNotEquals(0, ping(address, BACKEND_PORT, null), "the backend's address, from the default bridge");
        assertNotEquals(0, ping(bridgeGateway, Integer.parseInt(hostPort), null),
                "its loopback publish, through the default bridge's gateway");
        assertEquals(0, ping(address, BACKEND_PORT, network), "the same probe, once on the backend network");
    }

    private InspectContainerResponse backend() {
        List<Container> containers = dockerClient.listContainersCmd()
                .withLabelFilter(Map.of(BackendNetworks.MEMBER_LABEL, "neptune"))
                .withNameFilter(List.of(CLUSTER))
                .exec();
        assertEquals(1, containers.size(), "the cluster's backend container");
        return dockerClient.inspectContainerCmd(containers.get(0).getId()).exec();
    }

    /**
     * The exit status of an HTTP request to Gremlin Server at {@code host:port} from a container on Docker's default
     * bridge, also joined to {@code alsoOn} straight through Docker, past Floci's refusal, when it is set: 0 when the
     * server answered at all (its HTTP 400 for a plain {@code GET /gremlin} included). Bounded, since a connection
     * Docker's isolation drops would otherwise wait out TCP's timeout.
     */
    private int ping(String host, int port, String alsoOn) throws InterruptedException {
        CreateContainerResponse created = dockerClient.createContainerCmd(probeImage)
                .withEntrypoint("sh", "-c", "wget -T 5 -O /dev/null \"http://$0:$1/gremlin\" 2>&1 | grep -q 'HTTP/1'")
                .withCmd(host, String.valueOf(port))
                .exec();
        try {
            if (alsoOn != null) {
                dockerClient.connectToNetworkCmd().withNetworkId(alsoOn).withContainerId(created.getId()).exec();
            }
            dockerClient.startContainerCmd(created.getId()).exec();
            return dockerClient.waitContainerCmd(created.getId()).exec(new WaitContainerResultCallback())
                    .awaitStatusCode(60, TimeUnit.SECONDS);
        } finally {
            dockerClient.removeContainerCmd(created.getId()).withForce(true).exec();
        }
    }
}
