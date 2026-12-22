package io.floci.aws.services.msk;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.api.model.Volume;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.services.msk.MskNetworkChecks.Cluster;
import io.floci.aws.services.msk.MskNetworkChecks.Credentials;
import io.floci.aws.services.msk.MskNetworkChecks.Target;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestDockerClients;
import io.floci.aws.testutil.FreePorts;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.ResourceLock;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MSK with Floci in a container of its own, as a user's Docker setup runs it: a broker and the Kafka REST bridge of a
 * pipe that reads it are on MSK's internal backend network alone, and publish no port. Floci's container joins that
 * network, so the pipe delivers what a client in the cluster's own VPC produced at the broker's address there. A
 * container on Floci's network or in another account's VPC reaches none of the broker's listeners nor the bridge, while
 * the same probe reaches every one once it is on the backend network. Only a broker served in no VPC has a host
 * listener, the one port a relay publishes, on loopback as Floci's own is.
 *
 * <p>A Floci whose container has a hostname of its own runs its brokers on the network MSK's {@code docker-network}
 * names, and starts them again after a restart. On a network workloads share, a broker that checks its clients keeps
 * every listener that asks for no credentials inside its container.
 *
 * <p>A nightly check: it runs the image {@code nightly.checks.floci-image} names, which the nightly workflow builds
 * from the pull request's own code.
 */
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
@ResourceLock(ParallelLocks.PORTS)
class MskBackendNetworkFlociContainerNightlyIntegrationTest {

    private static final String OWNER = "000000000000";
    private static final String NEIGHBOUR = "111122223333";
    private static final int FLOCI_PORT = 4566;
    private static final int REST_PORT = 8082;

    private final List<Runnable> cleanup = new ArrayList<>();
    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String namespace = "nightly-msk-" + suffix;
    private final String flociNetwork = "floci-nightly-msk-" + suffix;
    private DockerClient docker;
    private String flociContainer;
    private URI endpoint;

    @BeforeEach
    void createFlocisNetwork() throws InterruptedException {
        assertTrue(DockerAvailability.isAvailable(), "the nightly check needs a Docker daemon");
        docker = TestDockerClients.local();
        cleanup.add(() -> {
            try {
                docker.close();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        // Floci's own network, as a compose project's default network is.
        docker.createNetworkCmd().withName(flociNetwork).withDriver("bridge").exec();
        cleanup.add(() -> removeNetwork(flociNetwork));
    }

    /** Starts Floci's container, under {@code hostname} unless it is null, with {@code settings} in its environment. */
    private void startFloci(String hostname, String... settings) throws IOException {
        String image = System.getProperty("nightly.checks.floci-image");
        assertNotNull(image, "the nightly check needs -Dnightly.checks.floci-image naming the Floci image to run");
        List<String> environment = new ArrayList<>(List.of(settings));
        environment.add("FLOCI_DOCKER_RESOURCE_NAMESPACE=" + namespace);
        int hostPort = FreePorts.loopbackIpv4Port();
        ExposedPort flociPort = ExposedPort.tcp(FLOCI_PORT);
        CreateContainerCmd create = docker.createContainerCmd(image)
                .withName("floci-nightly-msk-" + suffix)
                .withEnv(environment)
                .withExposedPorts(flociPort)
                .withHostConfig(HostConfig.newHostConfig()
                        .withNetworkMode(flociNetwork)
                        .withBinds(new Bind("/var/run/docker.sock", new Volume("/var/run/docker.sock")))
                        .withPortBindings(new PortBinding(Ports.Binding.bindIpAndPort("127.0.0.1", hostPort),
                                flociPort)));
        if (hostname != null) {
            create.withHostName(hostname);
        }
        flociContainer = create.exec().getId();
        cleanup.add(this::removeLeftovers);
        cleanup.add(this::stopFloci);
        docker.startContainerCmd(flociContainer).exec();
        awaitHealthy(hostPort);

        // A plain JUnit class has no Quarkus test setup to point RestAssured at Floci; the reset undoes it.
        endpoint = URI.create("http://localhost:" + hostPort);
        RestAssured.baseURI = "http://localhost";
        RestAssured.port = hostPort;
        RestAssuredJsonUtils.configureAwsContentTypes();
        cleanup.add(RestAssured::reset);
    }

    // Every action runs even when one before it fails, and assertAll reports each failure.
    @AfterEach
    void tearDown() {
        assertAll("cleanup", cleanup.reversed().stream().<Executable>map(action -> action::run).toList());
    }

    @Test
    void onlyFlociAndTheBridgeReachABrokerWhichOnlyItsVpcIsServed() throws Exception {
        startFloci(null);
        MskNetworkChecks checks = new MskNetworkChecks(docker, endpoint);
        Cluster cluster = checks.cluster(OWNER, "10.189");
        Cluster neighbour = checks.cluster(NEIGHBOUR, "10.190");
        Cluster outside = checks.clusterOutsideVpcs(OWNER);
        String backend = "floci-aws-" + namespace + "-backend-msk";
        InspectContainerResponse broker = checks.broker(cluster);

        Network network = docker.inspectNetworkCmd().withNetworkId(backend).exec();
        assertTrue(Boolean.TRUE.equals(network.getInternal()), "the backend network is internal");
        assertTrue(BackendNetworks.isBackendNetwork(network.getLabels()), String.valueOf(network.getLabels()));
        assertEquals(List.of(backend), MskNetworkChecks.networks(broker), "the broker's networks");
        assertEquals(Map.of(), published(broker), "the broker publishes no port");
        assertFalse(checks.hasHostRelay(cluster) || checks.hasHostRelay(neighbour),
                "no relay publishes a broker that is served in its VPC");
        assertEquals(cluster.brokerName() + ":" + RedpandaManager.KAFKA_PORT, checks.bootstrapBrokers(cluster));

        // From the VPC to a queue: Floci reads the broker through the bridge.
        String vpc = checks.vpcNetwork(cluster, backend);
        checks.assertProducesAndConsumes(vpc, List.of(cluster.brokerName() + ":" + cluster.brokerAddress()),
                checks.bootstrapBrokers(cluster), "orders", "paid");
        assertDeliveredByAPipe(cluster, "orders", "paid");
        InspectContainerResponse bridge = checks.component("pipes-kafka-rest-bridge");
        assertEquals(List.of(backend), MskNetworkChecks.networks(bridge), "the bridge's networks");
        assertEquals(Map.of(), published(bridge), "the bridge publishes no port");

        InspectContainerResponse hostRelay = checks.hostRelay(outside);
        assertPublishesTheHostListenerAlone(hostRelay, backend);
        checks.assertProducesAndConsumes("host", List.of(), checks.bootstrapBrokers(outside), "refunds", "sent");

        List<Target> listeners = Stream.of(MskNetworkChecks.listeners(broker, backend).stream(),
                MskNetworkChecks.listeners(checks.broker(outside), backend).stream(),
                Stream.of(MskNetworkChecks.hostListener(checks.broker(outside), backend),
                        new Target("the REST bridge", MskNetworkChecks.address(bridge, backend), REST_PORT)))
                .flatMap(Function.identity()).toList();
        List<Target> relays = List.of(
                new Target("the host listener's relay", MskNetworkChecks.address(hostRelay, backend + "-publish"),
                        RedpandaManager.KAFKA_HOST_LISTENER_PORT),
                new Target("the broker's address in its VPC", cluster.brokerAddress(), RedpandaManager.KAFKA_PORT));
        String neighbourVpc = checks.vpcNetwork(neighbour, backend);
        checks.assertConnects(true, neighbourVpc, null, List.of(new Target("the neighbour's own broker",
                neighbour.brokerAddress(), RedpandaManager.KAFKA_PORT)));
        for (String elsewhere : List.of(neighbourVpc, flociNetwork)) {
            checks.assertConnects(false, elsewhere, null, listeners);
            checks.assertConnects(false, elsewhere, null, relays);
        }
        checks.assertConnects(true, flociNetwork, backend, listeners);
    }

    /**
     * Asserts that {@code relay} alone is on the publishing network, and publishes 9093 and no other port on loopback.
     */
    private void assertPublishesTheHostListenerAlone(InspectContainerResponse relay, String backend) {
        assertEquals(List.of(backend, backend + "-publish"), MskNetworkChecks.networks(relay),
                "the host listener's relay's networks");
        assertEquals(Set.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT), published(relay).keySet(),
                "the ports the relay publishes");
        assertEquals("127.0.0.1", published(relay).get(RedpandaManager.KAFKA_HOST_LISTENER_PORT).getHostIp(),
                "published where Floci's own port is");
        Network publishing = docker.inspectNetworkCmd().withNetworkId(backend + "-publish").exec();
        assertEquals("false", publishing.getOptions().get("com.docker.network.bridge.enable_icc"),
                "the relays on the publishing network do not reach each other");
        assertEquals(Set.of(relay.getId()), publishing.getContainers().keySet(),
                "the containers on the publishing network");
    }

    @Test
    void aFlociWithAHostnameOfItsOwnRunsItsBrokersOnTheNetworkMsksSettingNames() throws Exception {
        startFloci("floci-msk", "FLOCI_SERVICES_MSK_DOCKER_NETWORK=" + flociNetwork, "FLOCI_STORAGE_MODE=persistent",
                "FLOCI_DOCKER_PUBLISHED_PORT_BIND_ADDRESS=127.0.0.1");
        MskNetworkChecks checks = new MskNetworkChecks(docker, endpoint);
        Cluster cluster = checks.cluster(OWNER, "10.191");
        InspectContainerResponse created = checks.broker(cluster);
        assertEquals(List.of(flociNetwork), MskNetworkChecks.networks(created), "the broker's networks");
        String byName = checks.bootstrapBrokers(cluster).split(",")[0];
        assertEquals(created.getName().substring(1) + ":" + RedpandaManager.KAFKA_PORT, byName);
        checks.assertProducesAndConsumes(flociNetwork, List.of(), byName, "orders", "paid");

        docker.restartContainerCmd(flociContainer).withTimeout(60).exec();
        awaitHealthy(endpoint.getPort());
        checks.awaitRestarted(cluster, created);

        checks.assertProducesAndConsumes(flociNetwork, List.of(), byName, "refunds", "sent");
    }

    @Test
    void onANetworkWorkloadsShareAScramClustersBrokerAnswersOnlyItsUsers() throws Exception {
        startFloci(null, "FLOCI_DOCKER_NETWORK=" + flociNetwork, "FLOCI_DOCKER_BACKENDS_ON_DOCKER_NETWORK=true");
        MskNetworkChecks checks = new MskNetworkChecks(docker, endpoint);
        Cluster cluster = checks.scramCluster(OWNER, "10.192");
        InspectContainerResponse broker = checks.broker(cluster);
        assertEquals(List.of(flociNetwork), MskNetworkChecks.networks(broker), "the broker's networks");
        assertEquals(Set.of(RedpandaManager.KAFKA_HOST_LISTENER_PORT), published(broker).keySet(),
                "the ports the broker publishes");

        // Floci makes the user through the admin API, which no other container reaches.
        Credentials user = new Credentials("alice", "alice-secret");
        checks.addScramUser(cluster, user);
        String byName = checks.scramBootstrapBrokers(cluster).split(",")[0];
        assertEquals(broker.getName().substring(1) + ":" + RedpandaManager.KAFKA_PORT, byName);
        checks.assertProducesAndConsumes(flociNetwork, List.of(), byName, user, "orders", "paid");
        checks.assertRefused(flociNetwork, List.of(), byName, null, "orders");
        checks.assertRefused(flociNetwork, List.of(), byName, new Credentials("alice", "bob-secret"), "orders");

        checks.assertConnects(false, flociNetwork, null, MskNetworkChecks.uncheckedListeners(broker, flociNetwork));
        // The same probe reaches the listener that checks its clients, and the admin API of a cluster without SCRAM.
        InspectContainerResponse open = checks.broker(checks.cluster(OWNER, "10.193"));
        checks.assertConnects(true, flociNetwork, null,
                List.of(MskNetworkChecks.internalListener(broker, flociNetwork),
                        MskNetworkChecks.adminApi(open, flociNetwork)));
    }

    /** Asserts that a pipe from {@code topic} of the cluster to a queue delivers the record holding {@code value}. */
    private void assertDeliveredByAPipe(Cluster cluster, String topic, String value) {
        try (SqsClient sqs = AwsTestClients.create(SqsClient.builder(), OWNER, MskNetworkChecks.REGION, endpoint)) {
            String queueUrl = sqs.createQueue(r -> r.queueName("msk-" + suffix)).queueUrl();
            String queueArn = sqs.getQueueAttributes(r -> r.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
            given().contentType("application/json")
                    .body("""
                            {"Source": "%s", "Target": "%s", "RoleArn": "arn:aws:iam::%s:role/pipe-role",
                             "DesiredState": "RUNNING", "SourceParameters": {"ManagedStreamingKafkaParameters":
                             {"TopicName": "%s", "StartingPosition": "TRIM_HORIZON"}}}
                            """.formatted(cluster.arn(), queueArn, OWNER, topic))
                    .when().post("/v1/pipes/msk-" + suffix)
                    .then().statusCode(200);
            // Kafka's records reach a pipe's target with their values in base64.
            String encoded = Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
            await("the pipe's delivery").atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(2))
                    .until(() -> sqs.receiveMessage(r -> r.queueUrl(queueUrl)).messages().stream()
                            .anyMatch(message -> message.body().contains(encoded)));
        }
    }

    /** The binding of each port the container publishes. */
    private static Map<Integer, Ports.Binding> published(InspectContainerResponse container) {
        return container.getNetworkSettings().getPorts().getBindings().entrySet().stream()
                .filter(port -> port.getValue() != null && port.getValue().length > 0)
                .collect(Collectors.toMap(port -> port.getKey().getPort(), port -> port.getValue()[0]));
    }

    private void awaitHealthy(int hostPort) {
        URI health = URI.create("http://127.0.0.1:" + hostPort + "/_floci/health");
        try (HttpClient http = HttpClient.newHttpClient()) {
            await("Floci's container to answer its health check").atMost(Duration.ofMinutes(3))
                    .pollInterval(Duration.ofSeconds(1)).ignoreExceptions()
                    .until(() -> http.send(HttpRequest.newBuilder(health).build(),
                            HttpResponse.BodyHandlers.discarding()).statusCode() == 200);
        }
    }

    // Stopped as a user stops it, which removes the containers it made and MSK's networks.
    private void stopFloci() {
        try {
            docker.stopContainerCmd(flociContainer).withTimeout(60).exec();
        } catch (NotFoundException | NotModifiedException expected) {
            // Gone, or stopped already: nothing to stop.
        } finally {
            try {
                docker.removeContainerCmd(flociContainer).withForce(true).withRemoveVolumes(true).exec();
            } catch (NotFoundException expected) {
                // Gone already.
            }
        }
    }

    // The containers, volumes and networks of this run's namespace that Floci's stop left.
    private void removeLeftovers() {
        for (Container container : docker.listContainersCmd().withShowAll(true)
                .withNameFilter(List.of(namespace)).exec()) {
            try {
                docker.removeContainerCmd(container.getId()).withForce(true).withRemoveVolumes(true).exec();
            } catch (NotFoundException expected) {
                // Removed meanwhile.
            }
        }
        // Docker answers no list at all when it has no volume.
        List<InspectVolumeResponse> volumes = docker.listVolumesCmd().exec().getVolumes();
        (volumes == null ? List.<InspectVolumeResponse>of() : volumes).stream()
                .filter(volume -> volume.getName().contains(namespace))
                .forEach(volume -> {
                    try {
                        docker.removeVolumeCmd(volume.getName()).exec();
                    } catch (NotFoundException expected) {
                        // Removed meanwhile.
                    }
                });
        docker.listNetworksCmd().exec().stream()
                .filter(network -> network.getName().contains(namespace))
                .forEach(network -> removeNetwork(network.getId()));
    }

    private void removeNetwork(String network) {
        try {
            docker.removeNetworkCmd(network).exec();
        } catch (NotFoundException expected) {
            // Removed meanwhile.
        }
    }
}
