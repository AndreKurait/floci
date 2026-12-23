package io.floci.aws.services.msk;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.Ports;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.kafka.KarapaceManager;
import io.floci.aws.services.msk.MskNetworkChecks.Cluster;
import io.floci.aws.services.msk.MskNetworkChecks.Target;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EksVpcNetworksProfile;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Two accounts' MSK clusters, each in a VPC of its own. A broker and the Kafka REST bridge that fronts it are on MSK's
 * backend network alone, so a container in the other account's VPC, in the cluster's own VPC or on Docker's default
 * bridge reaches none of their listeners there, while the same probe reaches every one once it is on that network. A
 * broker is served at its address in its own VPC: a Kafka client there bootstraps from its DNS name, produces and
 * consumes, and a container in the other VPC does not reach that address either.
 *
 * <p>The clients are given the brokers' names as host entries, as Floci's DNS server is not reachable from containers
 * on every runner.
 */
@QuarkusTest
@TestProfile(EksVpcNetworksProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class MskBackendNetworkDockerNightlyIntegrationTest {

    private static final String OWNER = "000000000000";
    private static final String NEIGHBOUR = "111122223333";
    private static final int REST_PORT = 8082;

    @Inject
    DockerClient docker;

    @Inject
    BackendNetworks backendNetworks;

    @Inject
    KarapaceManager karapaceManager;

    @Inject
    ContainerDetector containerDetector;

    @TestHTTPResource("/")
    URI endpoint;

    private MskNetworkChecks checks;

    @BeforeEach
    void requireDocker() throws InterruptedException {
        assumeTrue(DockerAvailability.isAvailable(), "Docker daemon must be available");
        // In a container the network is internal; MskBackendNetworkFlociContainerNightlyIntegrationTest checks that.
        assumeFalse(containerDetector.isRunningInContainer(), "checks the native layout");
        checks = new MskNetworkChecks(docker, endpoint);
    }

    @AfterEach
    void deleteClusters() {
        karapaceManager.stopManagedContainers();
        if (checks != null) {
            checks.deleteClusters();
        }
    }

    @Test
    void aContainerInAnotherVpcReachesNeitherABrokerNorItsRestBridge() throws Exception {
        Cluster cluster = checks.cluster(OWNER, "10.187");
        Cluster neighbour = checks.cluster(NEIGHBOUR, "10.188");
        String backend = backendNetworks.networkName(RedpandaManager.SERVICE);
        InspectContainerResponse broker = checks.broker(cluster);
        URI rest = karapaceManager.ensureStartedForMsk(cluster.arn(), broker.getName().substring(1) + ":"
                + RedpandaManager.KAFKA_PORT);
        InspectContainerResponse bridge = checks.component("pipes-kafka-rest-bridge");

        Network network = docker.inspectNetworkCmd().withNetworkId(backend).exec();
        assertTrue(BackendNetworks.isBackendNetwork(network.getLabels()), String.valueOf(network.getLabels()));
        assertEquals(List.of(backend), MskNetworkChecks.networks(broker), "the broker's networks");
        assertEquals(List.of(backend), MskNetworkChecks.networks(bridge), "the bridge's networks");
        assertEquals("127.0.0.1", published(broker, RedpandaManager.ADMIN_PORT).getHostIp());
        assertEquals("127.0.0.1", published(bridge, REST_PORT).getHostIp());

        // In its own VPC the broker is Kafka's, by the name it answers clients with.
        assertTrue(List.of(checks.bootstrapBrokers(cluster).split(","))
                .contains(cluster.brokerName() + ":" + RedpandaManager.KAFKA_PORT), checks.bootstrapBrokers(cluster));
        String vpc = checks.vpcNetwork(cluster, backend);
        checks.assertProducesAndConsumes(vpc, List.of(cluster.brokerName() + ":" + cluster.brokerAddress()),
                cluster.brokerName() + ":" + RedpandaManager.KAFKA_PORT, "orders", "paid");
        assertTrue(topics(rest).contains("\"orders\""), "the bridge, called by Floci, answers from the broker");

        List<Target> listeners = Stream.concat(MskNetworkChecks.listeners(broker, backend).stream(),
                Stream.of(MskNetworkChecks.hostListener(broker, backend),
                        new Target("the REST bridge", MskNetworkChecks.address(bridge, backend), REST_PORT)))
                .toList();
        List<Target> inVpc = List.of(new Target("the broker's address in its VPC", cluster.brokerAddress(),
                RedpandaManager.KAFKA_PORT));
        String neighbourVpc = checks.vpcNetwork(neighbour, backend);
        checks.assertConnects(true, neighbourVpc, null, List.of(new Target("the neighbour's own broker",
                neighbour.brokerAddress(), RedpandaManager.KAFKA_PORT)));
        checks.assertConnects(false, neighbourVpc, null, listeners);
        checks.assertConnects(false, neighbourVpc, null, inVpc);
        checks.assertConnects(false, neighbourVpc, null, throughGateway(neighbourVpc, broker, bridge));
        checks.assertConnects(false, vpc, null, listeners);
        checks.assertConnects(false, "bridge", null, listeners);
        checks.assertConnects(true, neighbourVpc, backend, listeners);
        checks.assertConnects(true, vpc, null, inVpc);
    }

    /** The ports only Floci calls, as a container on {@code network} finds the Docker host's: at its gateway. */
    private List<Target> throughGateway(String network, InspectContainerResponse broker,
                                        InspectContainerResponse bridge) {
        String gateway = docker.inspectNetworkCmd().withNetworkId(network).exec().getIpam().getConfig().getFirst()
                .getGateway();
        return List.of(
                new Target("the published admin API", gateway, hostPort(broker, RedpandaManager.ADMIN_PORT)),
                new Target("the published REST bridge", gateway, hostPort(bridge, REST_PORT)));
    }

    private static int hostPort(InspectContainerResponse container, int port) {
        return Integer.parseInt(published(container, port).getHostPortSpec());
    }

    private static Ports.Binding published(InspectContainerResponse container, int port) {
        Ports.Binding[] bindings = container.getNetworkSettings().getPorts().getBindings().get(ExposedPort.tcp(port));
        assertEquals(1, bindings.length, "the bindings of " + port);
        return bindings[0];
    }

    private static String topics(URI rest) throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(HttpRequest.newBuilder(rest.resolve("topics")).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
        }
    }
}
