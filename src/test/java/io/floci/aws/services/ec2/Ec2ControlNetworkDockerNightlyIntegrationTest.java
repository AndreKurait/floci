package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.net.Ec2ControlNetwork;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.TestImages;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;

import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * With Floci running natively, internal VPC networks and no security-group enforcement, instances reach Floci on the
 * EC2 control network: its gateway answers their metadata, AWS endpoint and DNS, and nothing else is reachable. Two
 * instances in different VPCs cannot reach each other on either network, a container on Docker's default bridge
 * cannot reach either, and an instance reaches none of the host's other addresses and nothing beyond its two networks'
 * subnets. A host service listening on every address answers on the gateway too, as on every Docker bridge's, so the
 * gateway's other ports are not checked here.
 */
@QuarkusTest
@TestProfile(Ec2ControlNetworkDockerNightlyIntegrationTest.Profile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 12, unit = TimeUnit.MINUTES)
class Ec2ControlNetworkDockerNightlyIntegrationTest {

    /**
     * Internal Docker-backed VPC networks, without security-group enforcement, under a namespace of their own, and
     * Floci's DNS listener for containers, off in other tests, whose port 53 the control network's DNS shares.
     */
    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.ec2.mock", "false",
                    "floci.services.ec2.vpc-networks.enabled", "true",
                    "floci.services.ec2.vpc-networks.internal", "true",
                    "floci.network.security-group-enforcement.enabled", "false",
                    "floci.dns.bridge-listener-enabled", "true",
                    "floci.docker.resource-namespace", "ec2-control-network-it");
        }
    }

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final int GUEST_PORT = 8080;
    /** Floci's IMDS, API endpoint and DNS from the guest, as an SDK in it would use them. */
    private static final String GUEST_CLIENT = """
            import os, socket
            from urllib.request import ProxyHandler, Request, build_opener
            opener = build_opener(ProxyHandler({}))
            imds = "http://169.254.169.254"
            token = opener.open(Request(imds + "/latest/api/token", method="PUT",
                headers={"X-aws-ec2-metadata-token-ttl-seconds": "60"}), timeout=2).read().decode()
            print("instance " + opener.open(Request(imds + "/latest/meta-data/instance-id",
                headers={"X-aws-ec2-metadata-token": token}), timeout=2).read().decode())
            print("api " + str(opener.open(os.environ["AWS_ENDPOINT_URL"] + "/_floci/health", timeout=5).status))
            print("dns " + socket.gethostbyname("probe.localhost.floci.io"))
            """;
    /** Tries a TCP connection to each {@code host:port} argument and prints {@code <host:port> open|closed}. */
    private static final String PROBE = """
            import socket, sys
            for target in sys.argv[1:]:
                host, port = target.rsplit(":", 1)
                s = socket.socket(); s.settimeout(3)
                try:
                    s.connect((host, int(port))); print(target + " open")
                except OSError:
                    print(target + " closed")
                finally:
                    s.close()
            """;

    @TestHTTPResource("/")
    URI endpoint;
    @Inject Ec2Service ec2;
    @Inject VpcNetworkManager networks;
    @Inject Ec2ControlNetwork controlNetwork;
    @Inject DockerClient docker;
    @Inject ContainerDetector containerDetector;
    @Inject EmulatorConfig config;
    @InjectMock AmiImageResolver images;

    // Catches: an instance on the shared network or Docker's default bridge, one that reaches another VPC's instance
    // or anything on the host but Floci's metadata, endpoint and DNS on the control network's gateway, or one with a
    // way out.
    @Test
    void instancesOnTheControlNetworkReachFlociThereAndNothingElse() {
        DockerAvailability.assumeLinuxDocker(docker);
        assumeFalse(containerDetector.isRunningInContainer(), "Floci in a container joins its VPC networks");
        when(images.resolveImage(anyString())).thenReturn(ResolvedAmiImage.minimal(TestImages.PYTHON_ALPINE));
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.of(REGION), endpoint)) {
            String vpcA = client.createVpc(r -> r.cidrBlock("10.193.0.0/16")).vpc().vpcId();
            String vpcB = client.createVpc(r -> r.cidrBlock("10.194.0.0/16")).vpc().vpcId();
            String subnetA = client.createSubnet(r -> r.vpcId(vpcA).cidrBlock("10.193.1.0/24")).subnet().subnetId();
            String subnetB = client.createSubnet(r -> r.vpcId(vpcB).cidrBlock("10.194.1.0/24")).subnet().subnetId();
            // As docker network prune removes the network Floci made at startup with nothing on it: a launch makes it
            // again, and Floci answers on its gateway as before.
            docker.removeNetworkCmd(controlNetwork.networkName()).exec();
            Instance a = launch(subnetA);
            Instance b = launch(subnetB);
            String bystander = null;
            try {
                bystander = startOnDefaultBridge();
                check(a, vpcA, b, vpcB, bystander);
            } finally {
                ec2.terminateInstances(REGION, List.of(a.getInstanceId(), b.getInstanceId()));
                await().atMost(Duration.ofSeconds(60)).until(() -> "terminated".equals(a.getState().getName())
                        && "terminated".equals(b.getState().getName()));
                if (bystander != null) {
                    docker.removeContainerCmd(bystander).withForce(true).exec();
                }
                client.deleteSubnet(r -> r.subnetId(subnetA));
                client.deleteSubnet(r -> r.subnetId(subnetB));
                client.deleteVpc(r -> r.vpcId(vpcA));
                client.deleteVpc(r -> r.vpcId(vpcB));
            }
        }
    }

    private void check(Instance a, String vpcA, Instance b, String vpcB, String bystander) {
        String gateway = controlNetwork.gateway().orElseThrow();
        String control = controlNetwork.networkName();
        Map<String, ContainerNetwork> onA = helperNetworks(a);
        Map<String, ContainerNetwork> onB = helperNetworks(b);
        String networkA = networks.networkNameFor(ACCOUNT, REGION, vpcA).orElseThrow();
        String networkB = networks.networkNameFor(ACCOUNT, REGION, vpcB).orElseThrow();
        assertEquals(Set.of(networkA, control), onA.keySet(), "on its VPC network and the control network alone");
        assertEquals(Set.of(networkB, control), onB.keySet(), "on its VPC network and the control network alone");
        assertEquals(0, a.getSshHostPort(), "no SSH host port from internal networks");

        // Floci answers on the gateway: metadata for this instance, the endpoint, and DNS with the gateway itself.
        String guest = await("the guest reaches Floci").atMost(Duration.ofSeconds(90))
                .pollInterval(Duration.ofSeconds(2)).until(() -> {
                    ContainerExec.Result result = ContainerExec.runMerged(docker, a.getDockerContainerId(),
                            new String[]{"python", "-c", GUEST_CLIENT}, 15);
                    return result.exitCode() == 0 ? result.stdout() : null;
                }, output -> output != null);
        assertTrue(guest.contains("instance " + a.getInstanceId()), guest);
        assertTrue(guest.contains("api 200"), guest);
        assertTrue(guest.contains("dns " + gateway), guest);

        serve(a);
        serve(b);
        String bVpc = onB.get(networkB).getIpAddress();
        String bControl = onB.get(control).getIpAddress();
        String aVpc = onA.get(networkA).getIpAddress();
        String aControl = onA.get(control).getIpAddress();
        // The listeners the probes below find closed are up: each instance reaches its own.
        assertEquals(List.of("127.0.0.1:" + GUEST_PORT + " open"), probe(b.getDockerContainerId(),
                "127.0.0.1:" + GUEST_PORT));
        assertEquals(List.of("127.0.0.1:" + GUEST_PORT + " open"), probe(a.getDockerContainerId(),
                "127.0.0.1:" + GUEST_PORT));

        int api = endpoint.getPort();
        int imds = config.services().ec2().imdsPort();
        List<String> targets = new ArrayList<>(List.of(
                bVpc + ":" + GUEST_PORT, bControl + ":" + GUEST_PORT,
                gateway + ":" + api, gateway + ":" + imds,
                "172.17.0.1:" + api, "172.17.0.1:" + imds, "1.1.1.1:80"));
        hostLanAddress().ifPresent(lan -> targets.addAll(List.of(lan + ":" + api, lan + ":" + imds)));
        List<String> fromA = probe(a.getDockerContainerId(), targets.toArray(String[]::new));
        assertEquals(List.of(
                bVpc + ":" + GUEST_PORT + " closed", bControl + ":" + GUEST_PORT + " closed",
                gateway + ":" + api + " open", gateway + ":" + imds + " open",
                "172.17.0.1:" + api + " closed", "172.17.0.1:" + imds + " closed", "1.1.1.1:80 closed"),
                fromA.subList(0, 7), fromA.toString());
        assertTrue(fromA.subList(7, fromA.size()).stream().allMatch(line -> line.endsWith(" closed")),
                "the host's LAN address is not reachable: " + fromA);

        // Docker's default bridge reaches neither instance.
        assertEquals(List.of(aVpc + ":" + GUEST_PORT + " closed", aControl + ":" + GUEST_PORT + " closed"),
                probe(bystander, aVpc + ":" + GUEST_PORT, aControl + ":" + GUEST_PORT));

        // No route beyond its two networks' subnets.
        ContainerExec.Result routes = ContainerExec.runMerged(docker, a.getDockerContainerId(),
                new String[]{"ip", "-4", "route"}, 10);
        assertEquals(0, routes.exitCode(), routes.summary());
        assertFalse(routes.stdout().contains("default"), routes.stdout());
        assertTrue(routes.stdout().lines().filter(line -> !line.isBlank()).allMatch(line ->
                line.contains("src " + aVpc) || line.contains("src " + aControl) || line.startsWith("169.254.")),
                "only its two networks' own subnets, and link-local metadata: " + routes.stdout());
    }

    private Instance launch(String subnet) {
        Instance instance = ec2.runInstances(REGION, "ami-alpine", "t3.micro", 1, 1, null, List.of(), subnet, null,
                List.of(), null, null).getInstances().getFirst();
        ec2.awaitContainerLaunch(instance);
        assertEquals("running", instance.getState().getName());
        return instance;
    }

    private Map<String, ContainerNetwork> helperNetworks(Instance instance) {
        String networkMode = docker.inspectContainerCmd(instance.getDockerContainerId()).exec()
                .getHostConfig().getNetworkMode();
        assertTrue(networkMode.startsWith("container:"), networkMode);
        InspectContainerResponse helper = docker.inspectContainerCmd(networkMode.substring("container:".length()))
                .exec();
        return helper.getNetworkSettings().getNetworks();
    }

    private void serve(Instance instance) {
        ContainerExec.Result started = ContainerExec.runMerged(docker, instance.getDockerContainerId(),
                new String[]{"sh", "-c", "nohup python -m http.server " + GUEST_PORT + " >/dev/null 2>&1 &"}, 10);
        assertEquals(0, started.exitCode(), started.summary());
        await().atMost(Duration.ofSeconds(20)).until(() -> probe(instance.getDockerContainerId(),
                "127.0.0.1:" + GUEST_PORT).getFirst().endsWith(" open"));
    }

    private List<String> probe(String containerId, String... targets) {
        String[] command = new String[targets.length + 3];
        command[0] = "python";
        command[1] = "-c";
        command[2] = PROBE;
        System.arraycopy(targets, 0, command, 3, targets.length);
        ContainerExec.Result result = ContainerExec.runMerged(docker, containerId, command, 60);
        assertEquals(0, result.exitCode(), result.summary());
        return result.stdout().lines().filter(line -> !line.isBlank()).toList();
    }

    /** A container on Docker's default bridge, as every workload Floci starts there is. */
    private String startOnDefaultBridge() {
        String id = docker.createContainerCmd(TestImages.PYTHON_ALPINE).withCmd("sleep", "600")
                .withLabels(Map.of("floci.test", "ec2-control-network-it")).exec().getId();
        docker.startContainerCmd(id).exec();
        return id;
    }

    /** This host's first IPv4 address outside loopback and Docker's own bridges, when it has one. */
    private static Optional<String> hostLanAddress() {
        try {
            return NetworkInterface.networkInterfaces()
                    .filter(nic -> {
                        try {
                            return nic.isUp() && !nic.isLoopback();
                        } catch (SocketException e) {
                            return false;
                        }
                    })
                    .filter(nic -> !nic.getName().startsWith("docker") && !nic.getName().startsWith("br-")
                            && !nic.getName().startsWith("veth"))
                    .flatMap(NetworkInterface::inetAddresses)
                    .filter(address -> address instanceof Inet4Address && !address.isLinkLocalAddress())
                    .map(address -> address.getHostAddress())
                    .findFirst();
        } catch (SocketException e) {
            return Optional.empty();
        }
    }
}
