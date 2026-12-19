package io.floci.aws.services.elasticache;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.WaitContainerResultCallback;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.Ports;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.testing.DockerAvailability;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.test.junit.QuarkusTest;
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
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A replication group's Valkey backend, which runs with protected mode off and answers every connection that reaches
 * it, is on ElastiCache's own backend network. The group comes up, so Floci reaches the backend there; a container on
 * Docker's default bridge, where Floci running natively puts the workloads it launches, does not, while the same
 * probe on the backend network does.
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("docker")
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class ElastiCacheBackendNetworkDockerNightlyIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20260412/us-east-1/elasticache/aws4_request";
    private static final String GROUP_ID = "it-ec-backend-network";
    private static final int BACKEND_PORT = 6379;

    @Inject
    DockerClient dockerClient;

    @Inject
    BackendNetworks backendNetworks;

    @Inject
    ContainerDetector containerDetector;

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "0")
    int httpPort;

    @ConfigProperty(name = "floci.services.elasticache.default-image")
    String image;

    @BeforeAll
    void createGroup() throws InterruptedException {
        assumeTrue(DockerAvailability.isAvailable(), "Docker daemon must be available");
        // In a container the network is internal and publishes nothing; the nightly runner runs Floci natively.
        assumeFalse(containerDetector.isRunningInContainer(), "checks the native layout");
        // Created only once Floci's own probe of the backend answered PONG: over the backend network.
        given().port(httpPort)
                .formParam("Action", "CreateReplicationGroup")
                .formParam("ReplicationGroupId", GROUP_ID)
                .formParam("ReplicationGroupDescription", "Backend network check")
                .formParam("Engine", "valkey")
                .formParam("CacheNodeType", "cache.t4g.micro")
                .formParam("NumCacheClusters", "1")
                .header("Authorization", AUTH_HEADER)
                .when().post("/")
                .then().statusCode(200)
                .body("CreateReplicationGroupResponse.CreateReplicationGroupResult.ReplicationGroup.Status",
                        equalTo("available"));
    }

    @AfterAll
    void deleteGroup() {
        given().port(httpPort)
                .formParam("Action", "DeleteReplicationGroup")
                .formParam("ReplicationGroupId", GROUP_ID)
                .header("Authorization", AUTH_HEADER)
                .post("/");
    }

    @Test
    void theBackendIsOnElastiCachesBackendNetworkAlone() {
        InspectContainerResponse backend = backend();
        String network = backendNetworks.networkName("elasticache");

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
        String network = backendNetworks.networkName("elasticache");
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
                .withLabelFilter(Map.of(ContainerStorageHelper.SERVICE_LABEL, "elasticache",
                        ContainerStorageHelper.RESOURCE_ID_LABEL, GROUP_ID))
                .exec();
        assertEquals(1, containers.size(), "the group's backend container");
        return dockerClient.inspectContainerCmd(containers.get(0).getId()).exec();
    }

    /**
     * The exit status of a {@code PING} to {@code host:port} from a container on Docker's default bridge, also joined
     * to {@code alsoOn} straight through Docker, past Floci's refusal, when it is set: 0 when the server answered
     * {@code PONG}. Bounded, since a connection Docker's isolation drops would otherwise wait out TCP's timeout.
     */
    private int ping(String host, int port, String alsoOn) throws InterruptedException {
        CreateContainerResponse created = dockerClient.createContainerCmd(image)
                .withEntrypoint("sh", "-c", "timeout 5 valkey-cli -h \"$0\" -p \"$1\" PING | grep -qx PONG")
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
