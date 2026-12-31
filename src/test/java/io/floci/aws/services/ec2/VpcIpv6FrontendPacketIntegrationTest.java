package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRoutingManager;
import io.floci.aws.testing.DockerAvailability;
import io.floci.core.docker.ContainerExec;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.IpPermission;

import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Real packets from guests with IPv6 to a dual-stack load balancer's node, at the address DNS gives for it. */
@QuarkusTest
@TestProfile(VpcIpv6FrontendPacketIntegrationTest.GuestIpv6.class)
@Timeout(240)
class VpcIpv6FrontendPacketIntegrationTest {
    private static final String ACCOUNT = "111111111111";
    private static final String OTHER_ACCOUNT = "222222222222";
    private static final String REGION = "us-east-1";
    private static final String SERVICE = "ipv6-frontend-packet-test";
    private static final int PORT = 8080;
    private static final int REFUSED = 7;
    private static final int TIMED_OUT = 28;
    private static final String ANSWER = """
            cat > /tmp/answer.sh <<'EOF'
            IFS= read -r request || exit 0
            from=$(printf '%s' "$SOCAT_PEERADDR" | tr -d '[]')
            printf 'HTTP/1.1 200 OK\\r\\nContent-Length: %d\\r\\nConnection: close\\r\\n\\r\\n%s' "${#from}" "$from"
            EOF
            """;

    public static class GuestIpv6 implements QuarkusTestProfile {
        private static final String NAMESPACE = "ipv6-frontend-" + UUID.randomUUID();

        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(Map.of(
                    "floci.services.ec2.mock", "false",
                    "floci.services.ec2.guest-ipv6", "true",
                    "floci.services.ec2.vpc-networks.enabled", "true",
                    "floci.services.ec2.aws-faithful-private-ip", "true",
                    "floci.network.security-group-enforcement.enabled", "true",
                    "floci.network.vpc-routing.enabled", "true",
                    "floci.docker.resource-namespace", NAMESPACE));
            String dnsAddress = System.getenv("FLOCI_TEST_HOST_DNS_ADDRESS");
            if (dnsAddress != null && !dnsAddress.isBlank()) {
                overrides.put("floci.dns.listen-address", dnsAddress);
            }
            return overrides;
        }
    }

    private record Vpc(String account, String id, String subnet, String group, String table, String gateway, String ipv6Block) {}

    private record Member(String account, String helper, String eni, String privateAddress, String ipv6Address,
                          String transport, String transportIpv6) {}

    @Inject EmulatorConfig config;
    @Inject DockerClient docker;
    @Inject ContainerBuilder containers;
    @Inject ContainerLifecycleManager lifecycle;
    @Inject Ec2Service service;
    @Inject VpcNetworkManager networks;
    @Inject SecurityGroupFirewallManager firewall;
    @Inject VpcRoutingManager routing;
    @TestHTTPResource URI endpoint;
    private final Deque<Executable> cleanup = new ArrayDeque<>();
    private Ec2Ipv6VpcRouter router;
    private String control;

    @BeforeEach
    void prepare(org.junit.jupiter.api.TestInfo info) throws InterruptedException {
        assumeTrue(DockerAvailability.isAvailable(), "Docker is required for IPv6 frontend packets");
        String name = "ipv6-frontend-" + UUID.randomUUID();
        control = name;
        assumeTrue("true".equals(System.getenv("GITHUB_ACTIONS")), "sets rules of the host, on a machine of one run alone");
        testName = info.getTestMethod().orElseThrow().getName();
        Map<String, String> options = testName.contains("Unprotected") || testName.contains("guestsReachTheNode")
                ? Map.of("com.docker.network.bridge.gateway_mode_ipv6", "nat-unprotected")
                : testName.contains("Trusted") || testName.contains("aRouterThatAKilled")
                ? Map.of("com.docker.network.bridge.trusted_host_interfaces", "br-floci+") : Map.of();
        System.out.println("PROBE " + testName + ": Floci's network has " + options);
        docker.createNetworkCmd().withName(name).withDriver("bridge").withEnableIpv6(true).withOptions(options)
                .withIpam(new Network.Ipam().withConfig(
                        new Network.Ipam.Config().withSubnet("fd5a:%x:%x::/64".formatted(
                                name.hashCode() & 0xffff, name.hashCode() >>> 16))
                                .withGateway("fd5a:%x:%x::1".formatted(name.hashCode() & 0xffff,
                                        name.hashCode() >>> 16)))).exec();
        cleanup.addFirst(() -> docker.removeNetworkCmd(name).exec());
        router = new Ec2Ipv6VpcRouter(docker, containers, lifecycle, config, networks);
        cleanup.addFirst(() -> router.retire());
        firewall.beforeHelperRemoval(helper -> router.withdraw(helper));
    }

    /**
     * With br_netfilter, Docker's rules apply to the IPv6 between two members of a VPC's network, and since this class'
     * own network has IPv6, Docker may have set them to drop it. The module stays once any network here needed it.
     */
    private void assumeTheHostLeavesBridgedIpv6Alone() {
        host("found", "cat /proc/sys/net/bridge/bridge-nf-call-ip6tables; sudo -n ip6tables -S FORWARD | head -n 1");
        accept("-I");
        cleanup.addFirst(() -> {
            counters("after " + testName);
            accept("-D");
        });
    }

    private String testName;

    @Test
    void probePlain() {
        probe();
    }

    @Test
    void probeUnprotected() {
        probe();
    }

    @Test
    void probeTrusted() {
        probe();
    }

    /** Who reaches the node, and who else reaches a container of Floci's network at a port it does not publish. */
    private void probe() {
        assumeTheHostLeavesBridgedIpv6Alone();
        host("versions", "docker version --format '{{.Server.Version}}'; ip6tables -V; uname -r");
        Vpc own = vpc(ACCOUNT, "10.88");
        Member node = member(own, true, true);
        Member neighbor = member(own, true, false);
        Member peer = member(own, true, false);
        String bystander = bystander(null);
        String bystanderAddress = docker.inspectContainerCmd(bystander).exec().getNetworkSettings().getNetworks()
                .get(control).getGlobalIPv6Address();
        listen(node.helper(), node.transportIpv6());
        listen(bystander, bystanderAddress);
        listen(peer.helper(), peer.ipv6Address());
        routing.publishFrontendListeners(ACCOUNT, REGION, node.eni(), node.helper(), Set.of(PORT), node.transport(),
                node.transportIpv6());
        everyoneFrom(own, "::/0");
        phase(testName, neighbor, peer, node);
        System.out.println("PROBE REACH " + testName + ": instance to another container of Floci's network "
                + request(neighbor.helper(), bystanderAddress).exitCode());

        String own6 = control;
        String other = "ipv6-other-" + UUID.randomUUID();
        docker.createNetworkCmd().withName(other).withDriver("bridge").withEnableIpv6(true).withIpam(new Network.Ipam()
                .withConfig(new Network.Ipam.Config().withSubnet("fd5b:1:2::/64").withGateway("fd5b:1:2::1"))).exec();
        cleanup.addFirst(() -> docker.removeNetworkCmd(other).exec());
        control = other;
        String stranger = bystander(null);
        control = own6;
        System.out.println("PROBE REACH " + testName + ": a container of another Docker network to the node "
                + request(stranger, node.transportIpv6()).exitCode() + ", to the other container "
                + request(stranger, bystanderAddress).exitCode());

        host("outside", "sudo -n ip netns add outside && sudo -n ip link add vo type veth peer name vi netns outside"
                + " && sudo -n ip link set vo up && sudo -n ip -6 addr add fd77::1/64 dev vo nodad"
                + " && sudo -n ip netns exec outside sh -c 'ip link set vi up; ip -6 addr add fd77::2/64 dev vi nodad;"
                + " ip -6 route add default via fd77::1'; sysctl net.ipv6.conf.all.forwarding; sleep 2");
        cleanup.addFirst(() -> host("outside", "sudo -n ip netns del outside; sudo -n ip link del vo"));
        host("REACH " + testName + ": a host with a route, to the host itself, the node, the other container",
                "for a in fd77::1 " + node.transportIpv6() + " " + bystanderAddress + "; do"
                + " if [ $a = fd77::1 ]; then sudo -n ip netns exec outside ping -6 -c 1 -W 1 $a >/dev/null; else"
                + " sudo -n ip netns exec outside curl --globoff -s -o /dev/null --max-time 2 \"http://[$a]:" + PORT
                + "/\"; fi; echo $?; done");
        host("ruleset", "sudo -n nft list ruleset ip6");
    }

    private void phase(String name, Member client, Member peer, Member node) {
        host("zero", "sudo -n ip6tables -Z; sudo -n ip6tables -t raw -Z");
        for (Member member : List.of(client, peer, node)) {
            execute(member.helper(), "ip", "-6", "neigh", "flush", "all");
        }
        List<Long> toPeer = new ArrayList<>();
        List<Long> toNode = new ArrayList<>();
        for (int attempt = 0; attempt < 3; attempt++) {
            toPeer.add(request(client.helper(), peer.ipv6Address()).exitCode());
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            toNode.add(request(client.helper(), node.transportIpv6()).exitCode());
        }
        System.out.println("PROBE PHASE " + name + ": instance to instance " + toPeer + ", to the node " + toNode);
        counters(name);
    }

    private static void counters(String when) {
        host("raw, " + when, "sudo -n ip6tables -t raw -L PREROUTING -v -n");
        host("filter, " + when, "sudo -n ip6tables -L FORWARD -v -n; sudo -n ip6tables -L DOCKER-USER -v -n");
    }

    private static void accept(String how) {
        host("accept", "sudo -n ip6tables " + how + " DOCKER-USER -i br-floci+ -o br-floci+ -j ACCEPT");
    }

    /** Probe: a command on the machine of the run. */
    private static void host(String what, String script) {
        try {
            Process process = new ProcessBuilder("bash", "-c", script).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            System.out.println("PROBE " + what + ": " + process.waitFor() + " "
                    + output.strip().replaceAll("\\s*\n\\s*", " | "));
        } catch (java.io.IOException | InterruptedException failure) {
            throw new IllegalStateException(failure);
        }
    }

    @AfterEach
    void retireOwnedResources() {
        assertAll("IPv6 frontend packet resources", cleanup);
        clients.values().forEach(Ec2Client::close);
    }

    @Test
    void guestsReachTheNodeByTheirRoutesAndGroupsAndNothingElseOnTheDockerNetwork() {
        assumeTheHostLeavesBridgedIpv6Alone();
        Vpc theirs = vpc(OTHER_ACCOUNT, "10.86");
        Vpc own = vpc(ACCOUNT, "10.87");
        Member node = member(own, true, true);
        Member guest = member(theirs, true, false);
        Member neighbor = member(own, true, false);
        Member withoutIpv6 = member(theirs, false, false);
        String bystander = bystander(null);
        String bystanderAddress = docker.inspectContainerCmd(bystander).exec().getNetworkSettings().getNetworks()
                .get(control).getGlobalIPv6Address();
        listen(node.helper(), node.transportIpv6());
        listen(node.helper(), node.transportIpv6(), PORT + 1);
        listen(bystander, bystanderAddress);
        listen(neighbor.helper(), neighbor.ipv6Address());
        routing.publishFrontendListeners(ACCOUNT, REGION, node.eni(), node.helper(), Set.of(PORT), node.transport(),
                node.transportIpv6());
        everyoneFrom(own, "::/0");

        assertEquals(spelled(neighbor.ipv6Address()), reaches(neighbor, node), "its own VPC needs no internet gateway");
        ends(TIMED_OUT, guest, node, "neither VPC has a route to an internet gateway");
        internetRoute(own);
        ends(TIMED_OUT, guest, node, "the guest's VPC has no route to an internet gateway");
        internetRoute(theirs);
        assertEquals(spelled(guest.ipv6Address()), reaches(guest, node), "the node sees the guest's own address");
        ends(REFUSED, withoutIpv6, node, "a client without IPv6 goes on to IPv4 at once");
        assertEquals(spelled(bystanderAddress), output(request(bystander, node.transportIpv6())),
                "a client on the Docker network is still answered there");

        ends(TIMED_OUT, guest.helper(), bystanderAddress, "nothing else on the Docker network");
        assertNotEquals(0, execute(routerId(), "ping", "-6", "-c", "1", "-W", "1", bystanderAddress).exitCode(),
                "the router has no route there");
        ends(TIMED_OUT, guest.helper(), "2001:db8::1", "nothing on the internet");
        ends(TIMED_OUT, guest.helper(), hostAddress(), "nothing on the host");
        assertEquals(TIMED_OUT, request(guest.helper(), node.transportIpv6(), PORT + 1).exitCode(),
                "no port without a listener of the load balancer");
        ends(TIMED_OUT, guest.helper(), node.ipv6Address(), "not the node's address in its VPC");
        ends(TIMED_OUT, guest.helper(), neighbor.ipv6Address(), "nothing else in its subnet");

        forged(guest, neighbor.ipv6Address(), node, routerId(), "floci_ipv6_router", "forward");
        output(execute(neighbor.helper(), "sh", "-c", "ip -6 route add \"$1/128\" via \"$2\" dev"
                        + " \"$(ip -6 route show default | sed 's/.* dev \\([^ ]*\\).*/\\1/')\"", "around-the-router",
                node.transportIpv6(), Ec2Ipv6VpcRouter.nodeLinkLocal(node.privateAddress())));
        forged(neighbor, bystanderAddress, node, node.helper(), "floci_ipv6_frontend", "arriving");

        noOneFrom(own, "::/0");
        ends(TIMED_OUT, guest, node, "the load balancer's group admits nobody");
        everyoneFrom(own, theirs.ipv6Block());
        assertEquals(spelled(guest.ipv6Address()), reaches(guest, node), "the group admits the guest's VPC");
        ends(TIMED_OUT, neighbor, node, "and not its own");
        ec2(ACCOUNT).authorizeSecurityGroupIngress(request -> request.groupId(own.group()).ipPermissions(
                permission -> permission.ipProtocol("tcp").fromPort(PORT).toPort(PORT)
                        .userIdGroupPairs(pair -> pair.groupId(own.group()))));
        assertEquals(spelled(neighbor.ipv6Address()), reaches(neighbor, node), "the group admits the neighbor's group");

        ec2(ACCOUNT).deleteRoute(request -> request.routeTableId(own.table()).destinationIpv6CidrBlock("::/0"));
        ends(TIMED_OUT, guest, node, "the load balancer's subnet has no way back");
        internetRoute(own);
        cleanup.addFirst(() -> ec2(ACCOUNT).deleteRoute(
                request -> request.routeTableId(own.table()).destinationIpv6CidrBlock("::/0")));
        assertEquals(spelled(guest.ipv6Address()), reaches(guest, node));

        Ec2Client other = ec2(OTHER_ACCOUNT);
        other.deleteRoute(request -> request.routeTableId(theirs.table()).destinationIpv6CidrBlock("::/0"));
        ends(TIMED_OUT, guest, node, "the guest's route is gone");
        String egressOnly = other.createEgressOnlyInternetGateway(request -> request.vpcId(theirs.id()))
                .egressOnlyInternetGateway().egressOnlyInternetGatewayId();
        cleanup.addFirst(() -> other.deleteEgressOnlyInternetGateway(
                request -> request.egressOnlyInternetGatewayId(egressOnly)));
        other.createRoute(request -> request.routeTableId(theirs.table()).destinationIpv6CidrBlock("::/0")
                .egressOnlyInternetGatewayId(egressOnly));
        cleanup.addFirst(() -> other.deleteRoute(
                request -> request.routeTableId(theirs.table()).destinationIpv6CidrBlock("::/0")));
        assertEquals(spelled(guest.ipv6Address()), reaches(guest, node), "by an egress-only internet gateway");

        String route = "[ -n \"$(ip -6 route show " + node.transportIpv6() + ")\" ]";
        output(execute(routerId(), "sh", "-c", route));
        router.withdraw(node.helper());
        assertNotEquals(0, execute(routerId(), "sh", "-c", route).exitCode(), "the router's route is gone");
        assertEquals("", output(execute(node.helper(), "sh", "-c", "ip -6 rule show | grep fwmark || true;"
                + " ip -o -6 addr show | grep fe80:ec2 || true")));
        RequestScopes.runAs(ACCOUNT, REGION, () -> assertTrue(router.serve(REGION, own.subnet(), networks.networkNameFor(
                ACCOUNT, REGION, own.id()).orElseThrow(), node.helper(), node.privateAddress(), node.transportIpv6())));
        assertEquals(spelled(guest.ipv6Address()), reaches(guest, node), "the node is served again");
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            firewall.unregister(node.eni());
            assertNotEquals(0, execute(routerId(), "sh", "-c", route).exitCode(), "the route goes with the node");
            routing.unregister(ACCOUNT, REGION, node.eni());
        });
        listen(bystander(node.transportIpv6()), node.transportIpv6());
        assertEquals(spelled(bystanderAddress), output(request(bystander, node.transportIpv6())),
                "another container has the node's address now");
        ends(TIMED_OUT, guest, node, "a guest does not reach it");
        ends(TIMED_OUT, neighbor, node, "nor does one in the load balancer's VPC");
    }

    /** Docker's network has IPv6 here, and peers have no rule against a node that must not be reached there. */
    @Test
    void anIpv4OnlyNodeHasNoIpv6OnceStartedOnItsVpcNetworkAndWithItsPolicy() {
        Vpc own = vpc(ACCOUNT, "10.89");
        Member peer = member(own, false, false);
        String eni = ec2(ACCOUNT).createNetworkInterface(request -> request.subnetId(own.subnet()).groups(own.group()))
                .networkInterface().networkInterfaceId();
        cleanup.addFirst(() -> ec2(ACCOUNT).deleteNetworkInterface(request -> request.networkInterfaceId(eni)));
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            service.holdNetworkInterfaceForService(REGION, eni);
            cleanup.addFirst(() -> RequestScopes.runAs(ACCOUNT, REGION,
                    () -> service.releaseNetworkInterfaceFromService(REGION, eni)));
            NetworkInterface networkInterface = service.describeNetworkInterfaces(REGION, List.of(eni), Map.of())
                    .networkInterfaces().getFirst();
            String address = networkInterface.getPrivateIpAddress();
            SecurityGroupFirewallManager.Namespace namespace = firewall.createIpv4Namespace(SERVICE,
                    UUID.randomUUID().toString(), ACCOUNT, REGION, Optional.of(control), Map.of());
            String helper = namespace.helperId();
            cleanup.addFirst(() -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                lifecycle.removeIfExistsStrict(helper);
                firewall.unregister(eni);
                routing.unregister(ACCOUNT, REGION, eni);
            }));
            assertNull(namespace.transportIpv6Address());
            assertEquals("", ipv6(helper), "on Docker's network, link-local addresses included");
            networks.attach(ACCOUNT, REGION, own.id(), own.subnet(), helper, address).orElseThrow();
            assertEquals("", ipv6(helper), "on the VPC's network");
            routing.attachPublicFrontend(ACCOUNT, REGION, networkInterface, helper);
            firewall.register(new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, own.id(), eni, address,
                    networkInterface.getIpv6Addresses(), namespace.transportAddress(), null, Set.of(own.group()),
                    service.describeSecurityGroups(REGION, List.of(own.group()), List.of(), Map.of()), List.of(), false,
                    Set.of(address), List.of(), Map.of(), true, false), helper, Map.of());
            routing.publishFrontendListeners(ACCOUNT, REGION, eni, helper, Set.of(PORT), namespace.transportAddress(),
                    null);
            assertEquals("", ipv6(helper), "with its policy and its routes");

            listenIpv4(helper, address);
            listenIpv4(peer.helper(), peer.privateAddress());
            assertNotEquals(0, requestIpv4(peer.helper(), address).exitCode(), "its group admits nobody yet");
            ec2(ACCOUNT).authorizeSecurityGroupIngress(request -> request.groupId(own.group()).ipPermissions(
                    permission -> permission.ipProtocol("tcp").fromPort(PORT).toPort(PORT)
                            .userIdGroupPairs(pair -> pair.groupId(own.group()))));
            assertEquals(peer.privateAddress(), output(requestIpv4(peer.helper(), address)), "inbound");
            assertEquals(address, output(requestIpv4(helper, peer.privateAddress())), "outbound");
        });
        assertNotEquals("", ipv6(member(own, true, true).helper()), "a dual-stack node keeps its addresses");
    }

    private String ipv6(String helper) {
        return output(execute(helper, "cat", "/proc/net/if_inet6"));
    }

    private void listenIpv4(String helper, String address) {
        output(execute(helper, "sh", "-c", ANSWER + """
                socat "TCP4-LISTEN:$1,bind=$2,reuseaddr,fork" 'EXEC:sh /tmp/answer.sh' >/tmp/answer.log 2>&1 &
                """, "listen", String.valueOf(PORT), address));
        await().atMost(Duration.ofSeconds(5)).until(() ->
                execute(helper, "ss", "-H", "-lnt").stdout().contains(":" + PORT + " "));
    }

    private ContainerExec.Result requestIpv4(String client, String address) {
        return execute(client, "curl", "--silent", "--show-error", "--connect-timeout", "1", "--max-time", "2",
                "http://" + address + ":" + PORT + "/");
    }

    @Test
    void aRouterThatAKilledFlociLeftGivesWayToTheNewOne() {
        assumeTheHostLeavesBridgedIpv6Alone();
        Vpc own = vpc(ACCOUNT, "10.88");
        member(own, true, false);
        String left = routerId();
        router = new Ec2Ipv6VpcRouter(docker, containers, lifecycle, config, networks);

        Member node = member(own, true, true);
        Member guest = member(own, true, false);
        listen(node.helper(), node.transportIpv6());
        routing.publishFrontendListeners(ACCOUNT, REGION, node.eni(), node.helper(), Set.of(PORT), node.transport(),
                node.transportIpv6());
        everyoneFrom(own, "::/0");

        assertNotEquals(left, routerId());
        assertEquals(spelled(guest.ipv6Address()), reaches(guest, node));
    }

    /** A packet with a sender that is not the client's own does not get through; {@code chain} counts it. */
    private void forged(Member client, String sender, Member node, String container, String table, String chain) {
        String count = "nft list chain inet " + table + " " + chain
                + " | sed -n 's/.*counter packets \\([0-9]*\\) .*drop.*/\\1/p' | head -n1";
        int before = Integer.parseInt(output(execute(container, "sh", "-c", count)));
        output(execute(client.helper(), "ip", "-6", "addr", "add", sender + "/128", "dev", "lo", "nodad"));
        assertNotEquals(0, request(client.helper(), node.transportIpv6(), PORT, "--interface", sender).exitCode());
        output(execute(client.helper(), "ip", "-6", "addr", "del", sender + "/128", "dev", "lo"));
        assertTrue(Integer.parseInt(output(execute(container, "sh", "-c", count))) > before,
                "dropped at " + table + ": " + sender);
    }

    private String hostAddress() {
        return docker.inspectNetworkCmd().withNetworkId(control).exec().getIpam().getConfig().stream()
                .map(Network.Ipam.Config::getGateway).filter(gateway -> gateway != null && gateway.contains(":"))
                .map(gateway -> gateway.replaceFirst("/.*", "")).findFirst().orElseThrow();
    }

    private final Map<String, Ec2Client> clients = new HashMap<>();

    private Ec2Client ec2(String account) {
        return clients.computeIfAbsent(account, ignored -> Ec2Client.builder().endpointOverride(endpoint)
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(account, "test")))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).build());
    }

    private Vpc vpc(String account, String prefix) {
        Ec2Client ec2 = ec2(account);
        software.amazon.awssdk.services.ec2.model.Vpc created = ec2.createVpc(request -> request
                .cidrBlock(prefix + ".0.0/16").amazonProvidedIpv6CidrBlock(true)).vpc();
        String vpc = created.vpcId();
        cleanup.addFirst(() -> ec2.deleteVpc(request -> request.vpcId(vpc)));
        String block = ec2.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock();
        String subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock(prefix + ".1.0/24")
                .ipv6CidrBlock(block.replace("/56", "/64"))).subnet().subnetId();
        cleanup.addFirst(() -> ec2.deleteSubnet(request -> request.subnetId(subnet)));
        String group = ec2.createSecurityGroup(request -> request.vpcId(vpc).groupName("ipv6")
                .description("IPv6 frontend packet test")).groupId();
        cleanup.addFirst(() -> ec2.deleteSecurityGroup(request -> request.groupId(group)));
        List<IpPermission> egress = ec2.describeSecurityGroups(request -> request.groupIds(group)).securityGroups()
                .getFirst().ipPermissionsEgress();
        if (egress.stream().noneMatch(permission -> !permission.ipv6Ranges().isEmpty())) {
            ec2.authorizeSecurityGroupEgress(request -> request.groupId(group).ipPermissions(
                    permission -> permission.ipProtocol("-1").ipv6Ranges(range -> range.cidrIpv6("::/0"))));
        }
        String gateway = ec2.createInternetGateway().internetGateway().internetGatewayId();
        cleanup.addFirst(() -> ec2.deleteInternetGateway(request -> request.internetGatewayId(gateway)));
        ec2.attachInternetGateway(request -> request.internetGatewayId(gateway).vpcId(vpc));
        cleanup.addFirst(() -> ec2.detachInternetGateway(request -> request.internetGatewayId(gateway).vpcId(vpc)));
        String table = ec2.describeRouteTables(request -> request.filters(filter -> filter.name("vpc-id").values(vpc)))
                .routeTables().getFirst().routeTableId();
        return new Vpc(account, vpc, subnet, group, table, gateway, block);
    }

    private Member member(Vpc vpc, boolean ipv6, boolean node) {
        String eni = ec2(vpc.account()).createNetworkInterface(request -> request.subnetId(vpc.subnet()).groups(vpc.group())
                .ipv6AddressCount(ipv6 ? 1 : null)).networkInterface().networkInterfaceId();
        cleanup.addFirst(() -> ec2(vpc.account()).deleteNetworkInterface(request -> request.networkInterfaceId(eni)));
        return RequestScopes.callAs(vpc.account(), REGION, () -> {
            service.holdNetworkInterfaceForService(REGION, eni);
            cleanup.addFirst(() -> RequestScopes.runAs(vpc.account(), REGION,
                    () -> service.releaseNetworkInterfaceFromService(REGION, eni)));
            NetworkInterface networkInterface = service.describeNetworkInterfaces(REGION, List.of(eni), Map.of())
                    .networkInterfaces().getFirst();
            String address = networkInterface.getPrivateIpAddress();
            SecurityGroupFirewallManager.Namespace namespace = firewall.createNamespace(SERVICE,
                    UUID.randomUUID().toString(), vpc.account(), REGION, Optional.of(control), Map.of(), Map.of(), null,
                    null, ipv6);
            String helper = namespace.helperId();
            cleanup.addFirst(() -> RequestScopes.runAs(vpc.account(), REGION, () -> {
                lifecycle.removeIfExistsStrict(helper);
                firewall.unregister(eni);
                routing.unregister(vpc.account(), REGION, eni);
            }));
            String network = networks.attach(vpc.account(), REGION, vpc.id(), vpc.subnet(), helper, address, ipv6)
                    .orElseThrow();
            if (node) {
                routing.attachPublicFrontend(vpc.account(), REGION, networkInterface, helper);
            }
            firewall.register(new SecurityGroupNftCompiler.Endpoint(vpc.account(), REGION, vpc.id(), eni, address,
                    networkInterface.getIpv6Addresses(), namespace.transportAddress(), namespace.transportIpv6Address(),
                    Set.of(vpc.group()), service.describeSecurityGroups(REGION, List.of(vpc.group()), List.of(), Map.of()),
                    List.of(), false, Set.of(address), List.of(), Map.of(), node, ipv6), helper, Map.of());
            if (node) {
                assertTrue(router.serve(REGION, vpc.subnet(), network, helper, address,
                        namespace.transportIpv6Address()));
            } else if (ipv6) {
                router.join(REGION, vpc.subnet(), network, vpc.ipv6Block());
                output(execute(helper, Ec2ContainerManager.guestIpv6Command(address,
                        networkInterface.getIpv6Addresses().getFirst(), vpc.ipv6Block())));
            }
            return new Member(vpc.account(), helper, eni, address, ipv6 ? networkInterface.getIpv6Addresses().getFirst() : null,
                    namespace.transportAddress(), namespace.transportIpv6Address());
        });
    }

    /** Another container on the Docker network, which no guest may reach. */
    private String bystander(String ipv6Address) {
        CreateContainerCmd create = docker.createContainerCmd(
                config.network().securityGroupEnforcement().helperImage());
        if (ipv6Address != null) {
            create.withIpv6Address(ipv6Address);
        }
        String id = create
                .withHostConfig(HostConfig.newHostConfig().withNetworkMode(control))
                .withEntrypoint("sleep").withCmd("300").withLabels(Map.of(
                        ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                        ContainerStorageHelper.SERVICE_LABEL, SERVICE)).exec().getId();
        cleanup.addFirst(() -> lifecycle.removeIfExistsStrict(id));
        docker.startContainerCmd(id).exec();
        return id;
    }

    private String routerId() {
        return docker.listContainersCmd().withLabelFilter(Map.of(Ec2Ipv6VpcRouter.LABEL, "true",
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config))).exec().getFirst()
                .getId();
    }

    /** Answers each request with the address it came from. */
    private void listen(String helper, String address) {
        listen(helper, address, PORT);
    }

    private void listen(String helper, String address, int port) {
        output(execute(helper, "sh", "-c", ANSWER + """
                socat "TCP6-LISTEN:$1,bind=[$2],reuseaddr,fork" 'EXEC:sh /tmp/answer.sh' >/tmp/answer.log 2>&1 &
                """, "listen", String.valueOf(port), address));
        await().atMost(Duration.ofSeconds(5)).until(() ->
                execute(helper, "ss", "-H", "-lnt").stdout().contains(":" + port + " "));
    }

    private String reaches(Member client, Member node) {
        return output(request(client.helper(), node.transportIpv6()));
    }

    private void ends(int curl, Member client, Member node, String why) {
        ends(curl, client.helper(), node.transportIpv6(), why);
    }

    private void ends(int curl, String client, String address, String why) {
        ContainerExec.Result result = request(client, address);
        assertEquals(curl, result.exitCode(), why + ": " + result.summary());
    }

    private ContainerExec.Result request(String client, String address) {
        return request(client, address, PORT);
    }

    private ContainerExec.Result request(String client, String address, int port, String... options) {
        List<String> command = new ArrayList<>(List.of("curl", "--globoff", "--silent", "--show-error", "--connect-timeout", "1",
                "--max-time", "2", "http://[" + address + "]:" + port + "/"));
        command.addAll(List.of(options));
        return execute(client, command.toArray(String[]::new));
    }

    /** The output, an IPv6 address in one spelling. */
    private static String output(ContainerExec.Result result) {
        assertEquals(0, result.exitCode(), result.summary());
        String text = result.stdout().strip();
        return text.matches("[0-9a-f:]*:[0-9a-f:]*") ? spelled(text) : text;
    }

    private static String spelled(String address) {
        return InetAddress.ofLiteral(address).getHostAddress();
    }

    private ContainerExec.Result execute(String helper, String... command) {
        return ContainerExec.run(docker, helper, command, 10).throwIfTimedOut(helper);
    }

    private void everyoneFrom(Vpc vpc, String block) {
        ec2(vpc.account()).authorizeSecurityGroupIngress(request -> request.groupId(vpc.group()).ipPermissions(permission(block)));
    }

    private void noOneFrom(Vpc vpc, String block) {
        ec2(vpc.account()).revokeSecurityGroupIngress(request -> request.groupId(vpc.group()).ipPermissions(permission(block)));
    }

    private static IpPermission permission(String block) {
        return IpPermission.builder().ipProtocol("tcp").fromPort(PORT).toPort(PORT + 1)
                .ipv6Ranges(range -> range.cidrIpv6(block)).build();
    }

    private void internetRoute(Vpc vpc) {
        ec2(vpc.account()).createRoute(request -> request.routeTableId(vpc.table()).destinationIpv6CidrBlock("::/0")
                .gatewayId(vpc.gateway()));
    }
}
