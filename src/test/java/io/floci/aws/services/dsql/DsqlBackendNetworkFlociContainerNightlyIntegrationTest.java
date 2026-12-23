package io.floci.aws.services.dsql;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.WaitContainerResultCallback;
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
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TestDockerClients;
import io.floci.aws.testutil.FreePorts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Aurora DSQL with Floci in a container of its own, as a user's Docker setup runs it: a cluster's database, which
 * trusts every connection that reaches it, is on DSQL's internal backend network, which Floci's container joins. The
 * cluster comes up, so Floci reaches the database there; a workload on Floci's own network does not, while the same
 * probe on the backend network does. It also records whether a container on the internal network reaches the Docker
 * host at the network's gateway address, as entry {@value #GATEWAY_ENTRY} of the test's report.
 *
 * <p>A nightly check: it runs the image {@code nightly.checks.floci-image} names, which the nightly workflow builds
 * from the pull request's own code.
 */
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
@ResourceLock(ParallelLocks.PORTS)
class DsqlBackendNetworkFlociContainerNightlyIntegrationTest {

    static final String GATEWAY_ENTRY = "internal-bridge-gateway";

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "eu-west-1";
    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
            + "/20261016/" + REGION + "/dsql/aws4_request, SignedHeaders=host, Signature=abc";
    private static final int FLOCI_PORT = 4566;
    private static final int POSTGRES_PORT = 5432;
    private static final Pattern IDENTIFIER = Pattern.compile("\"identifier\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern STATUS = Pattern.compile("\"status\"\\s*:\\s*\"([^\"]+)\"");

    private final List<Runnable> cleanup = new ArrayList<>();
    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String namespace = "nightly-dsql-" + suffix;
    private final String flociNetwork = "floci-nightly-dsql-" + suffix;
    private final HttpClient http = HttpClient.newHttpClient();
    private DockerClient docker;
    private String flociContainer;
    private int hostPort;
    /** The database's own image, which has {@code pg_isready} and is on this Docker once its container runs. */
    private String probeImage;

    @BeforeEach
    @Timeout(value = 4, unit = TimeUnit.MINUTES)
    void startFloci() throws InterruptedException, IOException {
        String image = System.getProperty("nightly.checks.floci-image");
        assertNotNull(image, "the nightly check needs -Dnightly.checks.floci-image naming the Floci image to run");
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

        hostPort = FreePorts.loopbackIpv4Port();
        ExposedPort flociPort = ExposedPort.tcp(FLOCI_PORT);
        flociContainer = docker.createContainerCmd(image)
                .withName("floci-nightly-dsql-" + suffix)
                .withEnv("FLOCI_DOCKER_RESOURCE_NAMESPACE=" + namespace)
                .withExposedPorts(flociPort)
                .withHostConfig(HostConfig.newHostConfig()
                        .withNetworkMode(flociNetwork)
                        .withBinds(new Bind("/var/run/docker.sock", new Volume("/var/run/docker.sock")))
                        .withPortBindings(new PortBinding(Ports.Binding.bindIpAndPort("127.0.0.1", hostPort),
                                flociPort)))
                .exec()
                .getId();
        cleanup.add(this::removeLeftovers);
        cleanup.add(this::stopFloci);
        docker.startContainerCmd(flociContainer).exec();
        URI health = URI.create("http://127.0.0.1:" + hostPort + "/_floci/health");
        await("Floci's container to answer its health check").atMost(Duration.ofMinutes(3))
                .pollInterval(Duration.ofSeconds(1)).ignoreExceptions()
                .until(() -> http.send(HttpRequest.newBuilder(health).build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode() == 200);
    }

    @AfterEach
    void tearDown() {
        List<Executable> actions = new ArrayList<>();
        for (int i = cleanup.size() - 1; i >= 0; i--) {
            actions.add(cleanup.get(i)::run);
        }
        assertAll("cleanup", actions);
    }

    @Test
    void theDatabaseIsOnAnInternalNetworkOnlyFlociJoins(TestReporter reporter) throws Exception {
        String cluster = createCluster();
        // ACTIVE only once Floci has reached the database and set it up: over the backend network.
        await("the cluster to be ACTIVE").atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(1))
                .until(() -> "ACTIVE".equals(status(cluster)));

        String backend = "floci-aws-" + namespace + "-backend-dsql";
        Network network = docker.inspectNetworkCmd().withNetworkId(backend).exec();
        assertTrue(Boolean.TRUE.equals(network.getInternal()), "the backend network is internal");
        assertTrue(BackendNetworks.isBackendNetwork(network.getLabels()), String.valueOf(network.getLabels()));
        InspectContainerResponse database = database(cluster);
        probeImage = database.getImageId();
        assertEquals(List.of(backend), List.copyOf(database.getNetworkSettings().getNetworks().keySet()));
        Ports.Binding[] published = database.getNetworkSettings().getPorts().getBindings()
                .get(ExposedPort.tcp(POSTGRES_PORT));
        assertTrue(published == null || published.length == 0, "the database publishes no port");
        assertTrue(docker.inspectContainerCmd(flociContainer).exec().getNetworkSettings().getNetworks()
                .containsKey(backend), "Floci's container joined the backend network");

        String address = database.getNetworkSettings().getNetworks().get(backend).getIpAddress();
        assertNotEquals(0, probe(flociNetwork, null, address, POSTGRES_PORT),
                "a workload on Floci's network reaches the database");
        assertEquals(0, probe(flociNetwork, backend, address, POSTGRES_PORT),
                "the same probe, once on the backend network");

        reporter.publishEntry(GATEWAY_ENTRY, gatewayReach(backend, network.getIpam().getConfig().get(0).getGateway()));
    }

    /**
     * Whether a container on the internal network {@code backend} reaches a listener of the Docker host's own on the
     * network's {@code gateway} address: {@code no-host-address} when the host has none there, {@code reachable} when
     * the listener accepted the probe's connection, {@code unreachable} when it did not.
     */
    private String gatewayReach(String backend, String gateway) throws Exception {
        ServerSocket listener = new ServerSocket();
        try {
            listener.bind(new InetSocketAddress(InetAddress.getByName(gateway), 0));
        } catch (BindException e) {
            listener.close();
            return "no-host-address";
        }
        try (listener) {
            listener.setSoTimeout(20_000);
            CompletableFuture<Boolean> accepted = CompletableFuture.supplyAsync(() -> {
                try (Socket ignored = listener.accept()) {
                    return true;
                } catch (SocketTimeoutException e) {
                    return false;
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });
            probe(backend, null, gateway, listener.getLocalPort());
            return accepted.get(30, TimeUnit.SECONDS) ? "reachable" : "unreachable";
        }
    }

    private String createCluster() throws Exception {
        String body = send(HttpRequest.newBuilder(dsql("/cluster"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"deletionProtectionEnabled\":false}")), 200);
        Matcher identifier = IDENTIFIER.matcher(body);
        assertTrue(identifier.find(), body);
        return identifier.group(1);
    }

    private String status(String cluster) throws Exception {
        Matcher status = STATUS.matcher(send(HttpRequest.newBuilder(dsql("/cluster/" + cluster)).GET(), 200));
        return status.find() ? status.group(1) : "";
    }

    private URI dsql(String path) {
        return URI.create("http://127.0.0.1:" + hostPort + path);
    }

    private String send(HttpRequest.Builder request, int expected) throws Exception {
        HttpResponse<String> response = http.send(request.header("Authorization", AUTH)
                .header("Content-Type", "application/json").build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(expected, response.statusCode(), response.body());
        return response.body();
    }

    private InspectContainerResponse database(String cluster) {
        List<Container> containers = docker.listContainersCmd()
                .withLabelFilter(Map.of(ContainerStorageHelper.SERVICE_LABEL, "dsql",
                        ContainerStorageHelper.RESOURCE_ID_LABEL, cluster))
                .exec();
        assertEquals(1, containers.size(), "the cluster's database container");
        return docker.inspectContainerCmd(containers.get(0).getId()).exec();
    }

    /**
     * The exit status of {@code pg_isready} against {@code host:port} from a container on {@code network}, also joined
     * to {@code alsoOn} straight through Docker when it is set: 0 when a PostgreSQL server answered.
     */
    private int probe(String network, String alsoOn, String host, int port) throws InterruptedException {
        CreateContainerResponse created = docker.createContainerCmd(probeImage)
                .withCmd("pg_isready", "-h", host, "-p", String.valueOf(port), "-t", "5")
                .withHostConfig(HostConfig.newHostConfig().withNetworkMode(network))
                .exec();
        try {
            if (alsoOn != null) {
                docker.connectToNetworkCmd().withNetworkId(alsoOn).withContainerId(created.getId()).exec();
            }
            docker.startContainerCmd(created.getId()).exec();
            return docker.waitContainerCmd(created.getId()).exec(new WaitContainerResultCallback())
                    .awaitStatusCode(60, TimeUnit.SECONDS);
        } finally {
            docker.removeContainerCmd(created.getId()).withForce(true).exec();
        }
    }

    // Stopped as a user stops it, which removes the backend network once its databases are gone.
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

    // The databases, volumes and networks of this run's namespace that Floci's stop left.
    private void removeLeftovers() {
        for (Container container : docker.listContainersCmd().withShowAll(true)
                .withNameFilter(List.of(namespace)).exec()) {
            try {
                docker.removeContainerCmd(container.getId()).withForce(true).withRemoveVolumes(true).exec();
            } catch (NotFoundException expected) {
                // Removed meanwhile.
            }
        }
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
