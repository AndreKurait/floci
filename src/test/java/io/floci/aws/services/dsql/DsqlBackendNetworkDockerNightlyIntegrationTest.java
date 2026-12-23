package io.floci.aws.services.dsql;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.WaitContainerResultCallback;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.Ports;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.dsql.dataplane.DsqlEndpoint;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * A DSQL cluster's database, which trusts every connection that reaches it, is on DSQL's own backend network: Floci's
 * IAM-authenticated connection reaches it, and a container on Docker's default bridge, where Floci running natively
 * puts the workloads it launches, does not, while the same probe on the backend network does.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("docker")
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class DsqlBackendNetworkDockerNightlyIntegrationTest {

    private static final int POSTGRES_PORT = 5432;

    @Inject
    DockerClient dockerClient;

    @Inject
    DsqlEndpoint endpoint;

    @Inject
    BackendNetworks backendNetworks;

    @Inject
    ContainerDetector containerDetector;

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "0")
    int httpPort;

    @ConfigProperty(name = "floci.services.dsql.image")
    String image;

    private DsqlClusterFixture cluster;

    @BeforeAll
    void createCluster() {
        // In a container the network is internal and publishes nothing; the nightly runner runs Floci natively.
        assumeFalse(containerDetector.isRunningInContainer(), "checks the native layout");
        cluster = new DsqlClusterFixture(httpPort, endpoint);
        cluster.create(dockerClient);
    }

    @AfterAll
    void deleteCluster() {
        cluster.delete();
    }

    @Test
    void theDatabaseIsOnDsqlsBackendNetworkAlone() {
        InspectContainerResponse database = database();
        Map<String, ContainerNetwork> networks = database.getNetworkSettings().getNetworks();

        assertEquals(List.of(backendNetworks.networkName("dsql")), List.copyOf(networks.keySet()));
        Network network = dockerClient.inspectNetworkCmd().withNetworkId(backendNetworks.networkName("dsql")).exec();
        assertTrue(BackendNetworks.isBackendNetwork(network.getLabels()), String.valueOf(network.getLabels()));
        assertEquals("dsql", network.getLabels().get(ContainerStorageHelper.SERVICE_LABEL));
        Ports.Binding[] published = database.getNetworkSettings().getPorts().getBindings()
                .get(ExposedPort.tcp(POSTGRES_PORT));
        assertEquals("127.0.0.1", published[0].getHostIp(), "Floci running natively publishes it on loopback alone");
    }

    @Test
    void flocisAuthenticatedConnectionStillReachesTheDatabase() throws Exception {
        try (Connection connection = cluster.connect("admin", cluster.adminToken());
             Statement statement = connection.createStatement();
             ResultSet row = statement.executeQuery("SELECT 1")) {
            assertTrue(row.next());
        }
    }

    @Test
    void aWorkloadOnTheDefaultBridgeCannotReachTheDatabaseButTheSameProbeOnItsNetworkCan() throws Exception {
        InspectContainerResponse database = database();
        String address = database.getNetworkSettings().getNetworks().get(backendNetworks.networkName("dsql"))
                .getIpAddress();
        String hostPort = database.getNetworkSettings().getPorts().getBindings()
                .get(ExposedPort.tcp(POSTGRES_PORT))[0].getHostPortSpec();
        String bridgeGateway = dockerClient.inspectNetworkCmd().withNetworkId("bridge").exec()
                .getIpam().getConfig().get(0).getGateway();

        assertNotEquals(0, probe(address, POSTGRES_PORT, false), "the database's address, from the default bridge");
        assertNotEquals(0, probe(bridgeGateway, Integer.parseInt(hostPort), false),
                "its loopback publish, through the default bridge's gateway");
        assertEquals(0, probe(address, POSTGRES_PORT, true), "the same probe, once on the backend network");
    }

    private InspectContainerResponse database() {
        List<Container> containers = dockerClient.listContainersCmd()
                .withLabelFilter(Map.of(ContainerStorageHelper.SERVICE_LABEL, "dsql",
                        ContainerStorageHelper.RESOURCE_ID_LABEL, cluster.identifier()))
                .exec();
        assertEquals(1, containers.size(), "the cluster's database container");
        return dockerClient.inspectContainerCmd(containers.get(0).getId()).exec();
    }

    /**
     * The exit status of {@code pg_isready} against {@code host:port} from a container on Docker's default bridge,
     * also joined to the backend network straight through Docker when {@code onBackendNetwork}, past Floci's refusal:
     * 0 when the server answered.
     */
    private int probe(String host, int port, boolean onBackendNetwork) throws InterruptedException {
        CreateContainerResponse created = dockerClient.createContainerCmd(image)
                .withCmd("pg_isready", "-h", host, "-p", String.valueOf(port), "-t", "5")
                .exec();
        try {
            if (onBackendNetwork) {
                dockerClient.connectToNetworkCmd().withNetworkId(backendNetworks.networkName("dsql"))
                        .withContainerId(created.getId()).exec();
            }
            dockerClient.startContainerCmd(created.getId()).exec();
            return dockerClient.waitContainerCmd(created.getId()).exec(new WaitContainerResultCallback())
                    .awaitStatusCode(60, TimeUnit.SECONDS);
        } finally {
            dockerClient.removeContainerCmd(created.getId()).withForce(true).exec();
        }
    }
}
