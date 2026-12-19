package io.floci.aws.services.appsync;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.WaitContainerResultCallback;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * AppSync's GraphQL sidecar, which serves whoever reaches it, is on AppSync's own backend network. Floci starts it and
 * finds it healthy there; a container on Docker's default bridge, where Floci running natively puts the workloads it
 * launches, does not reach it, while the same probe on the backend network does. Its resolver callbacks to Floci are
 * covered by {@code AppSyncJsResolverDockerNightlyIntegrationTest}.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class AppSyncBackendNetworkDockerNightlyIntegrationTest {

    private static final int GRAPHQL_PORT = 8181;

    @Inject
    DockerClient dockerClient;

    @Inject
    BackendNetworks backendNetworks;

    @Inject
    ContainerDetector containerDetector;

    @Inject
    GraphqlSidecarManager sidecar;

    @Inject
    EmulatorConfig config;

    @ConfigProperty(name = "floci.services.dsql.image")
    String probeImage;

    @BeforeAll
    void startTheSidecar() {
        SidecarContainersProfile.requireDockerAndImage("floci.services.appsync.graphql-image");
        // In a container the network is internal and publishes nothing; the nightly runner runs Floci natively.
        assumeFalse(containerDetector.isRunningInContainer(), "checks the native layout");
        // Returns once Floci reached the sidecar's health check: over the backend network.
        sidecar.ensureReady();
    }

    @Test
    void theSidecarIsOnAppSyncsBackendNetworkAloneAndPublishedOnLoopback() {
        InspectContainerResponse graphql = graphql();

        assertEquals(List.of(backendNetworks.networkName("appsync")),
                List.copyOf(graphql.getNetworkSettings().getNetworks().keySet()));
        Ports.Binding[] published = graphql.getNetworkSettings().getPorts().getBindings()
                .get(ExposedPort.tcp(GRAPHQL_PORT));
        assertEquals("127.0.0.1", published[0].getHostIp(), "Floci running natively publishes it on loopback alone");
    }

    @Test
    void aWorkloadOnTheDefaultBridgeCannotReachTheSidecarButTheSameProbeOnItsNetworkCan() throws Exception {
        InspectContainerResponse graphql = graphql();
        String network = backendNetworks.networkName("appsync");
        String address = graphql.getNetworkSettings().getNetworks().get(network).getIpAddress();
        String hostPort = graphql.getNetworkSettings().getPorts().getBindings()
                .get(ExposedPort.tcp(GRAPHQL_PORT))[0].getHostPortSpec();
        String bridgeGateway = dockerClient.inspectNetworkCmd().withNetworkId("bridge").exec()
                .getIpam().getConfig().get(0).getGateway();

        assertNotEquals(0, health(address, GRAPHQL_PORT, null), "the sidecar's address, from the default bridge");
        assertNotEquals(0, health(bridgeGateway, Integer.parseInt(hostPort), null),
                "its loopback publish, through the default bridge's gateway");
        assertEquals(0, health(address, GRAPHQL_PORT, network), "the same probe, once on the backend network");
    }

    private InspectContainerResponse graphql() {
        String namespace = ContainerStorageHelper.resourceNamespace(config);
        List<Container> containers = dockerClient.listContainersCmd()
                .withLabelFilter(Map.of(BackendNetworks.MEMBER_LABEL, "appsync"))
                .exec().stream()
                .filter(container -> container.getNames() != null
                        && List.of(container.getNames()).stream().anyMatch(name -> name.contains(namespace)))
                .toList();
        assertEquals(1, containers.size(), "the GraphQL sidecar this Floci started");
        return dockerClient.inspectContainerCmd(containers.get(0).getId()).exec();
    }

    /**
     * The exit status of a {@code GET /health} of {@code host:port} from a container on Docker's default bridge, also
     * joined to {@code alsoOn} straight through Docker, past Floci's refusal, when it is set: 0 when it answered.
     */
    private int health(String host, int port, String alsoOn) throws InterruptedException {
        CreateContainerResponse created = dockerClient.createContainerCmd(probeImage)
                .withCmd("wget", "-q", "-T", "5", "-O", "/dev/null", "http://" + host + ":" + port + "/health")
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
