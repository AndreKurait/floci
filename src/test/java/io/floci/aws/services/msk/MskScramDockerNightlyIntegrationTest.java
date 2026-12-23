package io.floci.aws.services.msk;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ExposedPort;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.kafka.KarapaceManager;
import io.floci.aws.services.msk.MskNetworkChecks.Cluster;
import io.floci.aws.services.msk.MskNetworkChecks.Credentials;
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

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A cluster whose clients sign in with SASL/SCRAM and in no other way. At its broker's address in the VPC and at its
 * host listener, a Kafka client with the credentials of an associated secret produces and consumes, and one with a
 * wrong password or with none is refused at the same address. The broker's listeners that ask for no credentials, its
 * admin API first, answer only inside its container. Floci's own Kafka REST bridge still reads the broker, through the
 * listener on MSK's backend network, and a pipe that names the associated secret delivers the topic's records.
 */
@QuarkusTest
@TestProfile(EksVpcNetworksProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class MskScramDockerNightlyIntegrationTest {

    private static final Credentials USER = new Credentials("alice", "alice-secret");
    private static final Credentials WRONG_PASSWORD = new Credentials("alice", "bob-secret");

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
    void onlyAClientWithAnAssociatedSecretsCredentialsUsesAScramCluster() throws Exception {
        Cluster cluster = checks.scramCluster("000000000000", "10.191");
        String secretArn = checks.addScramUser(cluster, USER);
        InspectContainerResponse broker = checks.broker(cluster);

        String backend = backendNetworks.networkName(RedpandaManager.SERVICE);
        String vpc = checks.vpcNetwork(cluster, backend);
        List<String> brokerInVpc = List.of(cluster.brokerName() + ":" + cluster.brokerAddress());
        String inVpc = cluster.brokerName() + ":" + RedpandaManager.KAFKA_PORT;
        checks.assertProducesAndConsumes(vpc, brokerInVpc, inVpc, USER, "orders", "paid");
        checks.assertRefused(vpc, brokerInVpc, inVpc, null, "orders");
        checks.assertRefused(vpc, brokerInVpc, inVpc, WRONG_PASSWORD, "orders");

        String onHost = "localhost:" + broker.getNetworkSettings().getPorts().getBindings()
                .get(ExposedPort.tcp(RedpandaManager.KAFKA_HOST_LISTENER_PORT))[0].getHostPortSpec();
        checks.assertProducesAndConsumes("host", List.of(), onHost, USER, "refunds", "sent");
        checks.assertRefused("host", List.of(), onHost, null, "refunds");
        checks.assertRefused("host", List.of(), onHost, WRONG_PASSWORD, "refunds");

        // What could change its users answers nowhere outside its container, not even to the Docker host.
        assertNull(broker.getNetworkSettings().getPorts().getBindings()
                .get(ExposedPort.tcp(RedpandaManager.ADMIN_PORT)), "the admin API is not published");
        checks.assertConnects(false, "host", null, MskNetworkChecks.uncheckedListeners(broker, backend));
        checks.assertConnects(true, "host", null, List.of(MskNetworkChecks.internalListener(broker, backend)));

        URI rest = karapaceManager.ensureStartedForMsk(cluster.arn(), broker.getName().substring(1) + ":"
                + RedpandaManager.KAFKA_PORT);
        assertTrue(topics(rest).contains("\"orders\""), "the bridge, called by Floci, answers from the broker");
        checks.assertDeliveredByAPipe(cluster, secretArn, "orders", "paid");
    }

    private static String topics(URI rest) throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(HttpRequest.newBuilder(rest.resolve("topics")).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
        }
    }
}
