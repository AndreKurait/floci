package io.floci.aws.services.aps;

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
import io.floci.aws.services.dsql.ExternalPostgresServer;
import io.floci.aws.testing.DockerAvailability;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The Cortex container behind AMP, which trusts whatever tenant a request names, is on AMP's own backend network.
 * It comes up, so Floci reaches it there; a container on Docker's default bridge, where Floci running natively puts
 * the workloads it launches, does not, while the same probe on the backend network does.
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("docker")
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class ApsCortexBackendNetworkDockerNightlyIntegrationTest {

    @Inject
    DockerClient dockerClient;

    @Inject
    BackendNetworks backendNetworks;

    @Inject
    ContainerDetector containerDetector;

    @Inject
    CortexSidecarManager cortex;

    @ConfigProperty(name = "floci.services.dsql.image")
    String probeImage;

    @BeforeAll
    void startCortex() throws InterruptedException {
        assumeTrue(DockerAvailability.isAvailable(), "Docker daemon must be available");
        // In a container the network is internal and publishes nothing; the nightly runner runs Floci natively.
        assumeFalse(containerDetector.isRunningInContainer(), "checks the native layout");
        ExternalPostgresServer.ensureImageCached(dockerClient, probeImage);
        // Ready only once Floci's own probe of Cortex answered: over the backend network.
        cortex.ensureReady();
    }

    @Test
    void cortexIsOnAmpsBackendNetworkAlone() {
        InspectContainerResponse container = cortexContainer();
        String network = backendNetworks.networkName(CortexSidecarManager.SERVICE);

        assertEquals(List.of(network), List.copyOf(container.getNetworkSettings().getNetworks().keySet()));
        Network inspected = dockerClient.inspectNetworkCmd().withNetworkId(network).exec();
        assertTrue(BackendNetworks.isBackendNetwork(inspected.getLabels()), String.valueOf(inspected.getLabels()));
        Ports.Binding[] published = container.getNetworkSettings().getPorts().getBindings()
                .get(ExposedPort.tcp(CortexSidecarManager.CORTEX_PORT));
        assertEquals("127.0.0.1", published[0].getHostIp(), "Floci running natively publishes it on loopback alone");
    }

    @Test
    void aWorkloadOnTheDefaultBridgeCannotReachCortexButTheSameProbeOnItsNetworkCan() throws Exception {
        InspectContainerResponse container = cortexContainer();
        String network = backendNetworks.networkName(CortexSidecarManager.SERVICE);
        String address = container.getNetworkSettings().getNetworks().get(network).getIpAddress();
        String hostPort = container.getNetworkSettings().getPorts().getBindings()
                .get(ExposedPort.tcp(CortexSidecarManager.CORTEX_PORT))[0].getHostPortSpec();
        String bridgeGateway = dockerClient.inspectNetworkCmd().withNetworkId("bridge").exec()
                .getIpam().getConfig().get(0).getGateway();

        assertNotEquals(0, probe(address, CortexSidecarManager.CORTEX_PORT, null),
                "Cortex's address, from the default bridge");
        assertNotEquals(0, probe(bridgeGateway, Integer.parseInt(hostPort), null),
                "its loopback publish, through the default bridge's gateway");
        assertEquals(0, probe(address, CortexSidecarManager.CORTEX_PORT, network),
                "the same probe, once on the backend network");
    }

    private InspectContainerResponse cortexContainer() {
        List<Container> containers = dockerClient.listContainersCmd()
                .withLabelFilter(Map.of(BackendNetworks.MEMBER_LABEL, CortexSidecarManager.SERVICE,
                        ContainerStorageHelper.COMPONENT_LABEL, "cortex"))
                .exec();
        assertEquals(1, containers.size(), "the Cortex container");
        return dockerClient.inspectContainerCmd(containers.get(0).getId()).exec();
    }

    /**
     * The exit status of an HTTP request to Cortex at {@code host:port} from a container on Docker's default bridge,
     * also joined to {@code alsoOn} straight through Docker, past Floci's refusal, when it is set: 0 when Cortex
     * answered at all, as it does a path it does not serve with a 404. Bounded, since a connection Docker's isolation
     * drops would otherwise wait out TCP's timeout.
     */
    private int probe(String host, int port, String alsoOn) throws InterruptedException {
        CreateContainerResponse created = dockerClient.createContainerCmd(probeImage)
                .withEntrypoint("sh", "-c",
                        "wget -T 5 -O /dev/null \"http://$0:$1/floci-probe\" 2>&1 | grep -q 'HTTP/1'")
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
