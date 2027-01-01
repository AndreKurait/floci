package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.net.Ec2ControlNetwork;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.PackagedFloci;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TestImages;
import io.floci.aws.testutil.FreePorts;
import io.floci.core.docker.ContainerExec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Floci is killed while an EC2 instance runs on its control network, and started again: the instance, which kept
 * running, reaches its metadata, the AWS endpoint and DNS as before, without a launch to open them, and new instances
 * still start next to it. A NAT gateway, whose container the killed Floci left on its address, starts again as well.
 * And a stopped instance outlives a run with EC2 in memory on the same port and directory, and a state reset in it.
 *
 * <p>Floci runs here as a user runs it natively, as {@link PackagedFloci} says.
 */
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 8, unit = TimeUnit.MINUTES)
@ResourceLock(ParallelLocks.PORTS)
class Ec2ControlNetworkRestartDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.US_EAST_1;
    private static final String AMI = "ami-control-network-restart";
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

    /** Security groups and routes as packets see them, which NAT gateways need, on VPC networks with a way out. */
    private static final List<String> PACKET_ROUTING = List.of(
            "-Dfloci.network.security-group-enforcement.enabled=true",
            "-Dfloci.network.vpc-routing.enabled=true",
            "-Dfloci.network.vpc-routing.public-aws-api=false",
            "-Dfloci.services.ec2.aws-faithful-private-ip=true",
            "-Dfloci.services.ec2.container-ips-routable=true",
            "-Dfloci.services.ec2.vpc-networks.internal=false");

    @TempDir
    Path directory;

    private PackagedFloci floci;
    private DockerClient docker;
    private int imdsPort;
    /** What a check sets beside the settings of all; of a setting given twice, the later one counts. */
    private List<String> settings = List.of();

    @BeforeEach
    void prepare() throws InterruptedException, IOException {
        int[] ports = FreePorts.anyInterfacePorts(2);
        imdsPort = ports[1];
        floci = new PackagedFloci(directory, "ec2-restart", ports[0]);
        docker = floci.docker();
        DockerAvailability.assumeLinuxDocker(docker);
        Files.writeString(directory.resolve("images.yaml"), """
                includeDefaultImages: true
                images:
                  - imageId: %s
                    dockerImage: %s
                    name: python-on-alpine
                    description: Runs the guest's client
                    architecture: x86_64
                    creationDate: '2026-12-22T00:00:00.000Z'
                """.formatted(AMI, TestImages.PYTHON_ALPINE));
    }

    @AfterEach
    void cleanUp() throws InterruptedException, IOException {
        if (floci != null) {
            floci.close();
        }
    }

    // Catches: a restarted Floci that leaves the instances still running on its control network without metadata, AWS
    // endpoint or DNS, or that makes the network again under them.
    @Test
    void anInstanceReachesFlociAgainOnceAKilledFlociIsBack() throws InterruptedException {
        startFloci("persistent");
        try (Ec2Client ec2 = client()) {
            String vpc = ec2.createVpc(r -> r.cidrBlock("10.195.0.0/16")).vpc().vpcId();
            String subnet = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.195.1.0/24")).subnet().subnetId();
            String instance = launch(ec2, subnet);
            InspectContainerResponse before = guestOf(instance);
            Network network = controlNetwork();
            assertFlociAnswers(before.getId(), instance, network);

            floci.kill();

            assertNotEquals(0, askFloci(before.getId()).exitCode(), "nothing answers the instance while Floci is gone");
            startFloci("persistent");
            assertFlociAnswers(before.getId(), instance, network);
            InspectContainerResponse after = guestOf(instance);
            assertEquals(before.getId(), after.getId());
            assertEquals(before.getState().getStartedAt(), after.getState().getStartedAt(), "it ran all along");
            assertEquals(network.getId(), controlNetwork().getId(), "the network it is on was kept");
            assertEquals("running", state(ec2, instance));

            // A launch, which looks at the network again, leaves the instance there what it has.
            String another = launch(ec2, subnet);
            assertFlociAnswers(guestOf(another).getId(), another, network);
            assertFlociAnswers(before.getId(), instance, network);

            ec2.terminateInstances(r -> r.instanceIds(instance, another));
            awaitState(ec2, instance, "terminated");
            awaitState(ec2, another, "terminated");
            ec2.deleteSubnet(r -> r.subnetId(subnet));
            ec2.deleteVpc(r -> r.vpcId(vpc));
        }
        // Stopped rather than killed, Floci removes its control network once nothing is on it.
        floci.stop();
        assertFalse(docker.listNetworksCmd().exec().stream().anyMatch(this::isControlNetwork),
                "a Floci that restarted still removes its control network");
    }

    // Catches: a Floci with EC2 in memory that takes, as it starts, is reset or stops, what the one before it keeps:
    // the stopped instance with its disk, the network of the default VPC, which both have under one name, or the stored
    // state. EC2's own mode, where there is one, decides for it, whatever the mode of the others is.
    @ParameterizedTest
    @CsvSource({"persistent, , memory, ", "memory, persistent, memory, ", "persistent, , persistent, memory"})
    void aRunInMemoryBetweenTwoOthersTakesNothingFromAStoppedInstance(String mode, String ec2Mode, String modeBetween,
                                                                      String ec2ModeBetween) throws Exception {
        startFloci(mode, ec2Mode);
        String instance;
        String guest;
        try (Ec2Client ec2 = client()) {
            instance = launchInTheDefaultVpc(ec2);
            guest = guestOf(instance).getId();
            assertEquals(0, ContainerExec.runMerged(docker, guest, new String[]{"sh", "-c", "echo kept > /kept.txt"}, 15)
                    .exitCode());
            ec2.stopInstances(r -> r.instanceIds(instance));
            awaitState(ec2, instance, "stopped");
        }
        floci.stop();

        startFloci(modeBetween, ec2ModeBetween);
        try (Ec2Client ec2 = client()) {
            assertEquals(List.of(), ec2.describeInstances().reservations(), "a run in memory knows no earlier instance");
            launchInTheDefaultVpc(ec2);
            floci.reset();
        }
        floci.stop();

        startFloci(mode, ec2Mode);
        try (Ec2Client ec2 = client()) {
            assertEquals("stopped", state(ec2, instance));
            ec2.startInstances(r -> r.instanceIds(instance));
            awaitState(ec2, instance, "running");
            assertEquals(guest, guestOf(instance).getId());
            assertEquals("kept\n",
                    ContainerExec.runMerged(docker, guest, new String[]{"cat", "/kept.txt"}, 15).stdout());
            ec2.terminateInstances(r -> r.instanceIds(instance));
            awaitState(ec2, instance, "terminated");
        }
        floci.stop();
    }

    // Catches: a restarted Floci whose NAT gateway can't take its address, which the killed one's container still holds,
    // and which stops the gateway's instances for it.
    @Test
    void aNatGatewayStartsAgainOnceAKilledFlociIsBack() throws InterruptedException {
        settings = PACKET_ROUTING;
        startFloci("persistent");
        try (Ec2Client ec2 = client()) {
            NatVpc vpc = natVpc(ec2);
            InspectContainerResponse before = guestOf(vpc.instance());
            String left = natContainers(vpc.nat()).getFirst().getId();

            floci.kill();

            assertEquals(List.of(left), natContainers(vpc.nat()).stream().map(Container::getId).toList());
            startFloci("persistent");
            floci.awaitOrLog("the gateway to run in a container of its own again", Duration.ofSeconds(90), () -> {
                List<Container> now = natContainers(vpc.nat());
                return now.size() == 1 && !left.equals(now.getFirst().getId())
                        && holds(now.getFirst(), vpc.natAddress());
            });
            assertEquals("running", state(ec2, vpc.instance()));
            assertEquals(before.getState().getStartedAt(), guestOf(vpc.instance()).getState().getStartedAt(),
                    "it ran all along");
        }
    }

    // Catches: a restarted Floci that removes a container for the address it holds, or for the gateway it names alone.
    @Test
    void anotherOwnersContainerOnTheNatGatewaysAddressStays() throws InterruptedException {
        settings = PACKET_ROUTING;
        startFloci("persistent");
        try (Ec2Client ec2 = client()) {
            NatVpc vpc = natVpc(ec2);
            Container left = natContainers(vpc.nat()).getFirst();
            String network = left.getNetworkSettings().getNetworks().values().stream()
                    .filter(joined -> vpc.natAddress().equals(joined.getIpAddress())).findFirst().orElseThrow()
                    .getNetworkID();
            floci.kill();
            docker.removeContainerCmd(left.getId()).withForce(true).exec();
            Map<String, String> labels = new HashMap<>(left.getLabels());
            labels.replaceAll((label, value) -> label.equals(ContainerStorageHelper.OWNER_LABEL)
                    || label.equals(ContainerStorageHelper.STATE_LABEL) ? "elsewhere/1" : value);
            String foreign = docker.createContainerCmd(TestImages.PYTHON_ALPINE)
                    .withName(floci.namespace() + "-foreign").withCmd("sleep", "600").withLabels(labels)
                    .withIpv4Address(vpc.natAddress())
                    .withHostConfig(HostConfig.newHostConfig().withNetworkMode(network)).exec().getId();
            docker.startContainerCmd(foreign).exec();

            startFloci("persistent");

            floci.awaitOrLog("Floci to try the gateway's address", Duration.ofSeconds(90), () -> floci.log()
                    .contains("Could not restore EC2 firewall for " + vpc.instance()));
            List<Container> now = natContainers(vpc.nat());
            assertEquals(List.of(foreign), now.stream().map(Container::getId).toList());
            assertEquals("running", now.getFirst().getState());
            assertTrue(holds(now.getFirst(), vpc.natAddress()));
        }
    }

    private record NatVpc(String nat, String natAddress, String instance) {
    }

    /** A running instance in a private subnet whose way out is a NAT gateway in a public one. */
    private NatVpc natVpc(Ec2Client ec2) {
        String vpc = ec2.createVpc(r -> r.cidrBlock("10.195.0.0/16")).vpc().vpcId();
        String internet = ec2.createInternetGateway().internetGateway().internetGatewayId();
        ec2.attachInternetGateway(r -> r.vpcId(vpc).internetGatewayId(internet));
        String main = ec2.describeRouteTables(r -> r.filters(f -> f.name("vpc-id").values(vpc))).routeTables()
                .getFirst().routeTableId();
        ec2.createRoute(r -> r.routeTableId(main).destinationCidrBlock("0.0.0.0/0").gatewayId(internet));
        String open = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.195.1.0/24")).subnet().subnetId();
        String closed = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.195.2.0/24")).subnet().subnetId();
        String address = ec2.allocateAddress(r -> r.domain("vpc")).allocationId();
        String nat = ec2.createNatGateway(r -> r.subnetId(open).allocationId(address)).natGateway().natGatewayId();
        floci.awaitOrLog("the gateway to be available", Duration.ofSeconds(90), () -> "available".equals(
                ec2.describeNatGateways(r -> r.natGatewayIds(nat)).natGateways().getFirst().stateAsString()));
        String table = ec2.createRouteTable(r -> r.vpcId(vpc)).routeTable().routeTableId();
        ec2.associateRouteTable(r -> r.routeTableId(table).subnetId(closed));
        ec2.createRoute(r -> r.routeTableId(table).destinationCidrBlock("0.0.0.0/0").natGatewayId(nat));
        String instance = launch(ec2, closed);
        assertEquals(1, natContainers(nat).size());
        return new NatVpc(nat, ec2.describeNatGateways(r -> r.natGatewayIds(nat)).natGateways().getFirst()
                .natGatewayAddresses().getFirst().privateIp(), instance);
    }

    /** The containers that name the gateway, whoever made them. */
    private List<Container> natContainers(String nat) {
        return docker.listContainersCmd().withShowAll(true).withLabelFilter(
                ContainerStorageHelper.resourceIdentityLabels("vpc-nat", nat, ACCOUNT, REGION.id())).exec();
    }

    private static boolean holds(Container container, String address) {
        return container.getNetworkSettings().getNetworks().values().stream()
                .anyMatch(joined -> address.equals(joined.getIpAddress()));
    }

    /** Starts Floci as {@link #startFloci(String)} does, with a storage mode of EC2's own unless it is null. */
    private void startFloci(String storageMode, String ec2StorageMode) {
        settings = ec2StorageMode == null ? List.of()
                : List.of("-Dfloci.storage.services.ec2.mode=" + ec2StorageMode);
        startFloci(storageMode);
    }

    /** Starts Floci on what the one before it stored, with this check's settings. */
    private void startFloci(String storageMode) {
        List<String> all = new ArrayList<>(List.of(
                "-Dfloci.dns.bridge-listener-enabled=true",
                "-Dfloci.network.security-group-enforcement.enabled=false",
                "-Dfloci.services.ec2.imds-port=" + imdsPort,
                "-Dfloci.services.ec2.image-catalog-path=" + directory.resolve("images.yaml"),
                "-Dfloci.services.ec2.vpc-networks.enabled=true",
                "-Dfloci.services.ec2.vpc-networks.internal=true"));
        all.addAll(settings);
        floci.start(storageMode, all);
    }

    private Ec2Client client() {
        return AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION, floci.endpoint());
    }

    private String launchInTheDefaultVpc(Ec2Client ec2) {
        return launch(ec2, null);
    }

    private String launch(Ec2Client ec2, String subnet) {
        String id = ec2.runInstances(r -> r.imageId(AMI).instanceType(InstanceType.T3_MICRO).minCount(1).maxCount(1)
                .subnetId(subnet)).instances().getFirst().instanceId();
        awaitState(ec2, id, "running");
        return id;
    }

    private void awaitState(Ec2Client ec2, String id, String state) {
        floci.awaitOrLog("instance " + id + " to be " + state, Duration.ofMinutes(2),
                () -> state.equals(state(ec2, id)));
    }

    private static String state(Ec2Client ec2, String id) {
        Instance instance = ec2.describeInstances(r -> r.instanceIds(id)).reservations().getFirst().instances()
                .getFirst();
        return instance.state().nameAsString();
    }

    /** The guest answers for {@code instance}, and resolves Floci's own names to the gateway of {@code network}. */
    private void assertFlociAnswers(String guest, String instance, Network network) {
        String gateway = network.getIpam().getConfig().getFirst().getGateway();
        String expected = "instance " + instance + "\napi 200\ndns " + gateway + "\n";
        floci.awaitOrLog("the instance to reach its metadata, the AWS endpoint and DNS at " + gateway,
                Duration.ofSeconds(90), () -> expected.equals(askFloci(guest).stdout()));
    }

    private ContainerExec.Result askFloci(String guest) {
        return ContainerExec.runMerged(docker, guest, new String[]{"python", "-c", GUEST_CLIENT}, 15);
    }

    /** The container of {@code instance} itself, not the one that holds its network namespace. */
    private InspectContainerResponse guestOf(String instance) {
        List<InspectContainerResponse> guests = docker.listContainersCmd()
                .withLabelFilter(ContainerStorageHelper.resourceIdentityLabels("ec2", instance, ACCOUNT, REGION.id()))
                .exec().stream().map(found -> docker.inspectContainerCmd(found.getId()).exec())
                .filter(found -> found.getHostConfig().getNetworkMode().startsWith("container:")).toList();
        assertEquals(1, guests.size(), () -> "containers of " + instance + ": " + guests);
        return guests.getFirst();
    }

    private Network controlNetwork() {
        List<Network> found = docker.listNetworksCmd().exec().stream().filter(this::isControlNetwork).toList();
        assertEquals(1, found.size(), () -> "control networks: " + found);
        return docker.inspectNetworkCmd().withNetworkId(found.getFirst().getId()).exec();
    }

    private boolean isControlNetwork(Network network) {
        return network.getName().contains(floci.namespace()) && network.getLabels() != null
                && Ec2ControlNetwork.COMPONENT.equals(network.getLabels().get(ContainerStorageHelper.COMPONENT_LABEL));
    }
}
