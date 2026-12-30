package io.floci.aws.services.elbv2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.PullImageResultCallback;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.api.model.Volume;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.AmiImageResolver;
import io.floci.aws.services.ec2.Ec2ImageCatalog;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TestDockerClients;
import io.floci.aws.testing.TestImages;
import io.floci.aws.testutil.FreePorts;
import io.floci.core.docker.ContainerExec;
import org.awaitility.core.ConditionTimeoutException;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.ResourceLock;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceStateName;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ActionTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.IpAddressType;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerSchemeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ProtocolEnum;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A guest without IPv6 of its own, whose group allows all of it, gets no connection over IPv6 to a load balancer's
 * node on Docker's network: not while the load balancer becomes dual-stack and IPv4-only again, and not while Floci is
 * killed and starts again beside the nodes it left, of either type. The guest asks every address the network can give a
 * node, several times a second, from before the first change to the end.
 *
 * <p>In every step the same guest reaches both nodes over IPv4, so it does ask. A dual-stack node's address is reset at
 * once, which is what its security group's policy does for a node it names, and a client that no security group
 * concerns is answered there, so somebody listens. The listeners run on while Floci is gone, so a guest let through
 * then, or while the next Floci starts, would be connected. VPC routes, which these nodes need, refuse the guest's IPv6
 * too.
 *
 * <p>A nightly check: it runs the image {@code nightly.checks.floci-image} names, which the nightly workflow builds
 * from the pull request's own code.
 */
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 15, unit = TimeUnit.MINUTES)
@ResourceLock(ParallelLocks.PORTS)
class ElbV2NodeIpv6FlociContainerNightlyIntegrationTest {

    private static final Logger LOG = Logger.getLogger(ElbV2NodeIpv6FlociContainerNightlyIntegrationTest.class);
    private static final String ACCOUNT = "111111111111";
    private static final Region REGION = Region.US_EAST_1;
    private static final int FLOCI_PORT = 4566;
    private static final String AMI = "ami-alpine";
    /** Of the network's IPv6 addresses Docker gives out these alone, after the gateway's. */
    private static final int LAST_ADDRESS = 63;
    private static final Duration LONGEST_PAUSE = Duration.ofSeconds(5);
    /** One line for each round: when, which addresses accepted a connection and which reset it. */
    private static final String GUEST = """
            import errno, selectors, socket, sys, time
            targets = [(socket.AF_INET6, sys.argv[1] + format(host, "x")) for host in range(2, int(sys.argv[2]) + 1)]
            targets += [(socket.AF_INET, node) for node in sys.argv[3:]]
            while True:
                waiting, callers, accepted, reset = selectors.DefaultSelector(), [], [], []
                for family, address in targets:
                    caller = socket.socket(family, socket.SOCK_STREAM)
                    callers.append(caller)
                    caller.setblocking(False)
                    if caller.connect_ex((address, 80)) in (0, errno.EINPROGRESS):
                        waiting.register(caller, selectors.EVENT_WRITE, address)
                end = time.monotonic() + 0.4
                while waiting.get_map() and time.monotonic() < end:
                    for key, _ in waiting.select(max(0, end - time.monotonic())):
                        waiting.unregister(key.fileobj)
                        error = key.fileobj.getsockopt(socket.SOL_SOCKET, socket.SO_ERROR)
                        if error == 0:
                            accepted.append(key.data)
                        elif error == errno.ECONNREFUSED:
                            reset.append(key.data)
                for caller in callers:
                    caller.close()
                waiting.close()
                print(int(time.time() * 1000), ",".join(accepted) or "-", ",".join(reset) or "-", flush=True)
                time.sleep(max(0, end - time.monotonic()))
            """;
    private static final String CLIENT = """
            import sys, urllib.request
            print(urllib.request.urlopen("http://" + sys.argv[1] + "/", timeout=3).read().decode())
            """;
    private static final String CONNECT = """
            import socket, sys
            socket.create_connection((sys.argv[1], 80), timeout=3).close()
            """;

    private final List<Runnable> cleanup = new ArrayList<>();
    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    /** Floci's resource namespace, which every container and network it makes is named with. */
    private final String namespace = "node-ipv6-" + suffix;
    private final String network = "floci-nightly-" + namespace;
    private final String prefix = "fd5b:%s:%s::".formatted(suffix.substring(0, 4), suffix.substring(4));
    private final HttpClient http = HttpClient.newHttpClient();
    private DockerClient docker;
    private String floci;
    private URI endpoint;
    private String guest;
    private Set<String> privateAddresses;

    private record Round(long at, Set<String> accepted, Set<String> reset) {
        static Round of(String line) {
            String[] parts = line.split(" ");
            return new Round(Long.parseLong(parts[0]), addresses(parts[1]), addresses(parts[2]));
        }

        private static Set<String> addresses(String list) {
            return "-".equals(list) ? Set.of() : spelledAll(Stream.of(list.split(",")));
        }
    }

    @BeforeEach
    @Timeout(value = 4, unit = TimeUnit.MINUTES)
    void startFloci() throws InterruptedException, IOException {
        String image = System.getProperty("nightly.checks.floci-image");
        assertNotNull(image, "the nightly check needs -Dnightly.checks.floci-image naming the Floci image to run");
        assertTrue(DockerAvailability.isAvailable(), "the nightly check needs a Docker daemon");
        docker = TestDockerClients.local();
        cleanup.add(this::closeDocker);
        LOG.infov("Docker {0}", docker.versionCmd().exec().getVersion());
        for (String needed : List.of(TestImages.PYTHON_ALPINE,
                new AmiImageResolver(new Ec2ImageCatalog()).resolve(AMI))) {
            assertTrue(docker.pullImageCmd(needed).exec(new PullImageResultCallback())
                    .awaitCompletion(2, TimeUnit.MINUTES), needed);
        }
        Map<String, String> options = new HashMap<>(Map.of("com.docker.network.bridge.enable_ip_masquerade", "false"));
        if (DockerAvailability.isDocker28OrLater(docker)) {
            options.put("com.docker.network.bridge.gateway_mode_ipv4", "nat-unprotected");
        }
        docker.createNetworkCmd().withName(network).withDriver("bridge").withOptions(options).withEnableIpv6(true)
                .withIpam(new Network.Ipam().withConfig(new Network.Ipam.Config().withSubnet(prefix + "/64")
                        .withIpRange(prefix + "/122").withGateway(prefix + "1"))).exec();
        cleanup.add(this::removeLeftovers);
        int port = FreePorts.loopbackIpv4Port();
        ExposedPort flociPort = ExposedPort.tcp(FLOCI_PORT);
        URI daemon = DefaultDockerClientConfig.createDefaultConfigBuilder().build().getDockerHost();
        String socket = "unix".equals(daemon.getScheme()) ? daemon.getPath() : "/var/run/docker.sock";
        floci = docker.createContainerCmd(image).withName("floci-nightly-container-" + namespace)
                .withEnv("FLOCI_DOCKER_RESOURCE_NAMESPACE=" + namespace, "FLOCI_DOCKER_NETWORK=" + network,
                        "FLOCI_STORAGE_MODE=persistent", "FLOCI_TLS_ENABLED=true",
                        "FLOCI_SERVICES_EC2_GUEST_IPV6=true", "FLOCI_SERVICES_EC2_AWS_FAITHFUL_PRIVATE_IP=true",
                        "FLOCI_SERVICES_EC2_CONTAINER_IPS_ROUTABLE=true",
                        "FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_ENABLED=true",
                        "FLOCI_NETWORK_VPC_ROUTING_ENABLED=true")
                .withExposedPorts(flociPort)
                .withHostConfig(HostConfig.newHostConfig().withNetworkMode(network)
                        .withBinds(new Bind(socket, new Volume("/var/run/docker.sock")))
                        .withPortBindings(new PortBinding(Ports.Binding.bindIpAndPort("127.0.0.1", port), flociPort)))
                .exec().getId();
        cleanup.add(this::stopFloci);
        docker.startContainerCmd(floci).exec();
        endpoint = URI.create("http://127.0.0.1:" + port);
        awaitFloci();
    }

    @AfterEach
    void tearDown() {
        List<Executable> actions = new ArrayList<>();
        cleanup.reversed().forEach(action -> actions.add(action::run));
        assertAll("cleanup", actions);
    }

    @Test
    void aGuestGetsNoIpv6ConnectionToANodeThroughChangesOfItsTypeAndKillsOfFloci() throws IOException {
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION, endpoint);
        cleanup.add(ec2::close);
        ElasticLoadBalancingV2Client elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), ACCOUNT,
                REGION, endpoint);
        cleanup.add(elb::close);
        String vpc = ec2.createVpc(r -> r.cidrBlock("10.95.0.0/16").amazonProvidedIpv6CidrBlock(true)).vpc().vpcId();
        String block = ec2.describeVpcs(r -> r.vpcIds(vpc)).vpcs().getFirst().ipv6CidrBlockAssociationSet().getFirst()
                .ipv6CidrBlock();
        String gateway = ec2.createInternetGateway().internetGateway().internetGatewayId();
        ec2.attachInternetGateway(r -> r.internetGatewayId(gateway).vpcId(vpc));
        String table = ec2.describeRouteTables(r -> r.filters(f -> f.name("vpc-id").values(vpc))).routeTables()
                .getFirst().routeTableId();
        ec2.createRoute(r -> r.routeTableId(table).destinationCidrBlock("0.0.0.0/0").gatewayId(gateway));
        ec2.createRoute(r -> r.routeTableId(table).destinationIpv6CidrBlock("::/0").gatewayId(gateway));
        String open = ec2.createSecurityGroup(r -> r.vpcId(vpc).groupName("everyone").description("Port 80")).groupId();
        ec2.authorizeSecurityGroupIngress(r -> r.groupId(open).ipPermissions(p -> p.ipProtocol("tcp").fromPort(80)
                .toPort(80).ipRanges(range -> range.cidrIp("0.0.0.0/0")).ipv6Ranges(range -> range.cidrIpv6("::/0"))));
        List<String> subnets = Stream.of(1, 2).map(number -> ec2.createSubnet(r -> r.vpcId(vpc)
                .cidrBlock("10.95." + number + ".0/24").ipv6CidrBlock(block.replace("00::/56", "0" + number + "::/64"))
                .availabilityZone(number == 1 ? "us-east-1a" : "us-east-1b")).subnet().subnetId()).toList();
        String balancer = elb.createLoadBalancer(r -> r.name("node-ipv6").scheme(LoadBalancerSchemeEnum.INTERNET_FACING)
                .ipAddressType(IpAddressType.IPV4).subnets(subnets).securityGroups(open)).loadBalancers().getFirst()
                .loadBalancerArn();
        elb.createListener(r -> r.loadBalancerArn(balancer).protocol(ProtocolEnum.HTTP).port(80).defaultActions(a -> a
                .type(ActionTypeEnum.FIXED_RESPONSE)
                .fixedResponseConfig(fixed -> fixed.statusCode("200").messageBody("answered"))));
        Set<String> first = nodes("IPv4-only nodes", balancer, Set.of(), false);
        privateAddresses = ec2.describeNetworkInterfaces(r -> r.filters(f -> f.name("group-id").values(open)))
                .networkInterfaces().stream().map(NetworkInterface::privateIpAddress).collect(Collectors.toSet());
        assertEquals(2, privateAddresses.size());
        String client = container("client", network, "sleep", "1200");
        guest = guest(ec2, vpc);

        refused("an IPv4-only load balancer", Set.of());

        elb.setIpAddressType(r -> r.loadBalancerArn(balancer).ipAddressType(IpAddressType.DUALSTACK));
        Set<String> second = nodes("dual-stack nodes", balancer, first, true);
        Set<String> named = answeredAndRefused("the load balancer became dual-stack", client, second);

        killFloci(balancer, second);
        for (String address : named) {
            output(ContainerExec.run(docker, client, new String[]{"python", "-c", CONNECT, address}, 10));
        }
        docker.startContainerCmd(floci).exec();
        awaitFloci();
        Set<String> third = nodes("dual-stack nodes of the second run", balancer, second, true);
        answeredAndRefused("Floci started beside dual-stack nodes", client, third);

        elb.setIpAddressType(r -> r.loadBalancerArn(balancer).ipAddressType(IpAddressType.IPV4));
        refused("the load balancer became IPv4-only", Set.of());
        assertEquals(third, nodes("the nodes that stay", balancer, second, true), "they keep their IPv6 addresses");

        killFloci(balancer, third);
        docker.startContainerCmd(floci).exec();
        awaitFloci();
        Set<String> fourth = nodes("IPv4-only nodes of the third run", balancer, third, false);
        refused("Floci started beside nodes that kept their IPv6 addresses", Set.of());

        elb.setIpAddressType(r -> r.loadBalancerArn(balancer).ipAddressType(IpAddressType.DUALSTACK));
        answeredAndRefused("the load balancer became dual-stack in the third run", client,
                nodes("dual-stack nodes of the third run", balancer, fourth, true));

        List<Round> all = rounds();
        for (int round = 1; round < all.size(); round++) {
            long pause = all.get(round).at() - all.get(round - 1).at();
            assertTrue(pause < LONGEST_PAUSE.toMillis(), "the guest did not ask for " + pause + " ms");
        }
        LOG.infov("{0} rounds of {1} IPv6 addresses, none accepted", all.size(), LAST_ADDRESS - 1);
    }

    /** Waits for two nodes, none {@code earlier}, which have IPv6 or have none, link-local addresses included. */
    private Set<String> nodes(String what, String balancer, Set<String> earlier, boolean ipv6) {
        try {
            return await(what).atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(1)).ignoreExceptions()
                    .until(() -> running(balancer), found -> found.size() == 2
                            && found.stream().noneMatch(earlier::contains)
                            && found.stream().allMatch(node -> ipv6 != interfaces(node).isEmpty()));
        } catch (ConditionTimeoutException late) {
            throw new AssertionError(what + ": " + running(balancer) + ", earlier " + earlier + flociLog(), late);
        }
    }

    /** Kills Floci, which leaves its nodes and their listeners running. */
    private void killFloci(String balancer, Set<String> nodes) {
        docker.killContainerCmd(floci).exec();
        await("Floci to be gone").atMost(Duration.ofSeconds(30))
                .until(() -> !Boolean.TRUE.equals(docker.inspectContainerCmd(floci).exec().getState().getRunning()));
        assertEquals(nodes, running(balancer), "a killed Floci leaves its nodes");
    }

    private Set<String> running(String balancer) {
        return docker.listContainersCmd().withLabelFilter(Map.of(ElbV2VpcNetworkManager.BALANCER_LABEL, balancer))
                .exec().stream().map(Container::getId).collect(Collectors.toSet());
    }

    private String interfaces(String node) {
        return output(ContainerExec.run(docker, node, new String[]{"cat", "/proc/net/if_inet6"}, 10));
    }

    /** The nodes' IPv6 addresses, at which {@code client} is answered and the guest is reset. */
    private Set<String> answeredAndRefused(String when, String client, Set<String> nodes) {
        Set<String> addresses = spelledAll(nodes.stream().map(node -> docker.inspectContainerCmd(node).exec()
                .getNetworkSettings().getNetworks().get(network).getGlobalIPv6Address()));
        Set<String> asked = spelledAll(IntStream.rangeClosed(2, LAST_ADDRESS)
                .mapToObj(host -> prefix + Integer.toHexString(host)));
        assertTrue(asked.containsAll(addresses), "the guest asks for the nodes' addresses: " + addresses);
        for (String address : addresses) {
            try {
                await("the client at " + address).atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(1))
                        .untilAsserted(() -> assertEquals("answered", output(ContainerExec.run(docker, client,
                                new String[]{"python", "-c", CLIENT, "[" + address + "]"}, 10))));
            } catch (ConditionTimeoutException late) {
                throw new AssertionError(when + ": " + late.getMessage() + flociLog(), late);
            }
        }
        refused(when, addresses);
        return addresses;
    }

    /**
     * Waits for three new rounds in which the guest reached both nodes over IPv4 and was reset at each address of
     * {@code named}. No round so far may have reached anything else, which is judged first.
     */
    private void refused(String when, Set<String> named) {
        int before = rounds().size();
        AssertionError unseen = null;
        try {
            await(when).atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(1))
                    .until(() -> rounds().stream().skip(before).filter(round -> round.accepted()
                            .containsAll(privateAddresses) && round.reset().containsAll(named)).count() >= 3);
        } catch (ConditionTimeoutException late) {
            List<Round> all = rounds();
            unseen = new AssertionError(when + ": the guest at " + privateAddresses + ", reset at " + named
                    + ", its last rounds " + all.subList(Math.max(0, all.size() - 5), all.size()) + flociLog(), late);
        }
        List<Round> through = rounds().stream()
                .filter(round -> !privateAddresses.containsAll(round.accepted())).toList();
        assertEquals(List.of(), through, () -> when + ": connections over IPv6. On the network: "
                + docker.inspectNetworkCmd().withNetworkId(network).exec().getContainers());
        if (unseen != null) {
            throw unseen;
        }
    }

    private List<Round> rounds() {
        return log(guest, false).lines().filter(line -> line.matches("\\d+ \\S+ \\S+")).map(Round::of).toList();
    }

    /**
     * What asks as an instance in a subnet without IPv6 does: a container in the instance's network namespace, as its
     * image has no Python. It runs on while Floci does not.
     */
    private String guest(Ec2Client ec2, String vpc) {
        String subnet = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.95.3.0/24").availabilityZone("us-east-1a"))
                .subnet().subnetId();
        String group = ec2.createSecurityGroup(r -> r.vpcId(vpc).groupName("guest").description("All IPv6 out"))
                .groupId();
        if (ec2.describeSecurityGroups(r -> r.groupIds(group)).securityGroups().getFirst().ipPermissionsEgress()
                .stream().allMatch(permission -> permission.ipv6Ranges().isEmpty())) {
            ec2.authorizeSecurityGroupEgress(r -> r.groupId(group).ipPermissions(p -> p.ipProtocol("-1")
                    .ipv6Ranges(range -> range.cidrIpv6("::/0"))));
        }
        String id = ec2.runInstances(r -> r.imageId(AMI).instanceType(InstanceType.T3_MICRO).minCount(1)
                .maxCount(1).subnetId(subnet).securityGroupIds(group)).instances().getFirst().instanceId();
        awaitRunning(ec2, id);
        Map<String, String> helper = new HashMap<>(
                ContainerStorageHelper.resourceIdentityLabels("ec2", id, ACCOUNT, REGION.id()));
        helper.put(ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true");
        String holder = docker.listContainersCmd().withLabelFilter(helper).exec().getFirst().getId();
        assertNotEquals("", interfaces(holder), "Docker's network gives the guest an IPv6 address there");
        List<String> command = new ArrayList<>(List.of("python", "-c", GUEST, prefix, String.valueOf(LAST_ADDRESS)));
        command.addAll(privateAddresses);
        return container("guest", "container:" + holder, command.toArray(String[]::new));
    }

    private void awaitRunning(Ec2Client ec2, String id) {
        AtomicReference<Instance> last = new AtomicReference<>();
        try {
            await("the instance to leave pending").atMost(Duration.ofMinutes(4)).pollInterval(Duration.ofSeconds(1))
                    .until(() -> {
                        last.set(ec2.describeInstances(r -> r.instanceIds(id)).reservations().getFirst().instances()
                                .getFirst());
                        return last.get().state().name() != InstanceStateName.PENDING;
                    });
        } catch (ConditionTimeoutException late) {
            throw new AssertionError(late.getMessage() + flociLog(), late);
        }
        if (last.get().state().name() != InstanceStateName.RUNNING) {
            throw new AssertionError("the instance is " + last.get().state().nameAsString() + ": "
                    + last.get().stateReason() + flociLog());
        }
    }

    private String container(String name, String mode, String... command) {
        String id = docker.createContainerCmd(TestImages.PYTHON_ALPINE).withName(namespace + "-" + name)
                .withHostConfig(HostConfig.newHostConfig().withNetworkMode(mode)).withCmd(command)
                .exec().getId();
        cleanup.add(() -> ignoringMissing(() -> docker.removeContainerCmd(id).withForce(true).exec()));
        docker.startContainerCmd(id).exec();
        return id;
    }

    private void awaitFloci() {
        try {
            await("Floci's container to answer its health check").atMost(Duration.ofMinutes(3))
                    .pollInterval(Duration.ofSeconds(1)).ignoreExceptions()
                    .until(() -> http.send(HttpRequest.newBuilder(endpoint.resolve("/_floci/health"))
                            .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.discarding())
                            .statusCode() == 200);
        } catch (ConditionTimeoutException late) {
            throw new AssertionError(late.getMessage() + flociLog(), late);
        }
    }

    private String flociLog() {
        List<String> lines = log(floci, true).lines().toList();
        return "\nFloci's newest log lines:\n"
                + String.join("\n", lines.subList(Math.max(0, lines.size() - 200), lines.size()));
    }

    private String log(String container, boolean errors) {
        StringBuilder log = new StringBuilder();
        try {
            docker.logContainerCmd(container).withStdOut(true).withStdErr(errors)
                    .exec(new ResultCallback.Adapter<Frame>() {
                        @Override
                        public void onNext(Frame frame) {
                            log.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                        }
                    }).awaitCompletion(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        return log.toString();
    }

    private static String output(ContainerExec.Result result) {
        assertEquals(0, result.exitCode(), result.summary());
        return result.stdout().strip();
    }

    /** The addresses, each in one spelling. */
    private static Set<String> spelledAll(Stream<String> addresses) {
        return addresses.map(address -> InetAddress.ofLiteral(address).getHostAddress()).collect(Collectors.toSet());
    }

    private void closeDocker() {
        try {
            docker.close();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // Stopped as a user stops it, which removes the containers and networks it made.
    private void stopFloci() {
        try {
            docker.stopContainerCmd(floci).withTimeout(60).exec();
        } catch (NotFoundException | NotModifiedException expected) {
            // Gone, or stopped already: nothing to stop.
        }
    }

    // Floci's own container and network, and what a stop that timed out left.
    private void removeLeftovers() {
        docker.listContainersCmd().withShowAll(true).withNameFilter(List.of(namespace)).exec()
                .forEach(container -> ignoringMissing(() -> docker.removeContainerCmd(container.getId())
                        .withForce(true).withRemoveVolumes(true).exec()));
        docker.listNetworksCmd().withNameFilter(namespace).exec()
                .forEach(found -> ignoringMissing(() -> docker.removeNetworkCmd(found.getId()).exec()));
    }

    private static void ignoringMissing(Runnable removal) {
        try {
            removal.run();
        } catch (NotFoundException expected) {
            // Removed meanwhile.
        }
    }
}
