package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import io.floci.aws.services.ec2.net.VpcIpv6Blocks;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/** Real packets from guests with IPv6 to a dual-stack load balancer's node, at the address DNS gives for it, and to each other. */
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
    void prepare() throws InterruptedException {
        assumeTrue(DockerAvailability.isAvailable(), "Docker is required for IPv6 frontend packets");
        dockerNetwork("fd5a");
        router = newRouter();
        cleanup.addFirst(() -> router.retire());
        firewall.beforeHelperRemoval(helper -> router.withdraw(helper));
    }

    private Ec2Ipv6VpcRouter newRouter() {
        return newRouter(lifecycle);
    }

    private Ec2Ipv6VpcRouter newRouter(ContainerLifecycleManager lifecycle) {
        return new Ec2Ipv6VpcRouter(docker, containers, lifecycle, config, networks,
                () -> VpcIpv6Blocks.of(service.ipv6BlocksOfEachVpc()));
    }

    /** The Docker network of the nodes and guests made from now on, with an IPv6 range that begins with {@code first}. */
    private void dockerNetwork(String first) {
        String name = "ipv6-frontend-" + UUID.randomUUID();
        control = name;
        docker.createNetworkCmd().withName(name).withDriver("bridge").withEnableIpv6(true)
                .withIpam(new Network.Ipam().withConfig(
                        new Network.Ipam.Config().withSubnet("%s:%x:%x::/64".formatted(first,
                                name.hashCode() & 0xffff, name.hashCode() >>> 16))
                                .withGateway("%s:%x:%x::1".formatted(first, name.hashCode() & 0xffff,
                                        name.hashCode() >>> 16)))).exec();
        cleanup.addFirst(() -> docker.removeNetworkCmd(name).exec());
    }

    /**
     * With br_netfilter, Docker's rules apply to the IPv6 between two members of a VPC's network, and since this class'
     * own network has IPv6, Docker may have set them to drop it. The module stays once any network here needed it.
     */
    private void assumeTheHostLeavesBridgedIpv6Alone() {
        assumeTrue(new BridgedIpv6Filter(docker).filteredBridge(control).isEmpty(),
                "This host filters IPv6 on Docker bridges (br_netfilter), see Guest IPv6 in docs/services/ec2.md");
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
        assertEquals(spelled(guest.ipv6Address()), output(request(guest.helper(), neighbor.ipv6Address())),
                "a guest there has a way by the same two routes");

        forged(guest, neighbor.ipv6Address(), node, routerId(), "floci_ipv6_router", "forward");
        forged(guest, "2600:beef::1", node, routerId(), "floci_ipv6_router", "forward");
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

    @Test
    void guestsInTwoVpcsReachEachOtherWhereTheRoutesOfBothLeadToAnInternetGateway() {
        assumeTheHostLeavesBridgedIpv6Alone();
        Vpc here = vpc(ACCOUNT, "10.90");
        Vpc there = vpc(OTHER_ACCOUNT, "10.91");
        Member near = member(here, true, false);
        Member far = member(there, true, false);
        for (Member each : List.of(near, far)) {
            listen(each.helper(), each.ipv6Address());
        }
        everyoneFrom(here, "::/0");
        everyoneFrom(there, "::/0");

        closed(near, far, "no route");
        internetRoute(here);
        closed(near, far, "only the one VPC has a route");
        closed(far, near, "only the one VPC has a route");
        output(execute(far.helper(), "sh", "-c", """
                touch /tmp/datagrams
                socat -u "UDP6-RECV:$1,bind=[$2]" OPEN:/tmp/datagrams,append >/tmp/datagrams.log 2>&1 &
                """, "datagrams", String.valueOf(PORT), far.ipv6Address()));
        await().atMost(Duration.ofSeconds(5)).until(() ->
                execute(far.helper(), "ss", "-H", "-lnu").stdout().contains(":" + PORT + " "));
        ec2(OTHER_ACCOUNT).authorizeSecurityGroupIngress(request -> request.groupId(there.group()).ipPermissions(
                permission -> permission.ipProtocol("udp").fromPort(PORT).toPort(PORT)
                        .ipv6Ranges(range -> range.cidrIpv6("::/0"))));
        datagram(near, far, "one-way");
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(3)).until(() -> datagrams(far).isEmpty());
        internetRoute(there);
        datagram(near, far, "both");
        await().atMost(Duration.ofSeconds(5)).until(() -> datagrams(far).equals("both"));
        open(near, far);
        open(far, near);
        ends(TIMED_OUT, near.helper(), there.ipv6Block().replace("/56", "ffff"), "an address nobody has");

        noOneFrom(there, "::/0");
        closed(near, far, "the group admits nobody");
        everyoneFrom(there, near.ipv6Address() + "/128");
        open(near, far);

        endsWithTheRoute(here, near, far);
        endsWithTheRoute(there, near, far);

        Ec2Client ec2 = ec2(ACCOUNT);
        String egressOnly = ec2.createEgressOnlyInternetGateway(request -> request.vpcId(here.id()))
                .egressOnlyInternetGateway().egressOnlyInternetGatewayId();
        ec2.createRoute(request -> request.routeTableId(here.table()).destinationIpv6CidrBlock(there.ipv6Block())
                .egressOnlyInternetGatewayId(egressOnly));
        open(near, far);
        closed(far, near, "an egress-only internet gateway lets nothing in, and the more specific route decides");
        ec2.deleteEgressOnlyInternetGateway(request -> request.egressOnlyInternetGatewayId(egressOnly));
        closed(near, far, "the more specific route is a blackhole");
        ec2.deleteRoute(request -> request.routeTableId(here.table()).destinationIpv6CidrBlock(there.ipv6Block()));
        open(near, far);
        open(far, near);

        ec2(OTHER_ACCOUNT).detachInternetGateway(request -> request.internetGatewayId(there.gateway()).vpcId(there.id()));
        closed(near, far, "the other VPC's internet gateway is detached");
        ec2(OTHER_ACCOUNT).attachInternetGateway(request -> request.internetGatewayId(there.gateway()).vpcId(there.id()));
        open(near, far);

        String table = ec2.createRouteTable(request -> request.vpcId(here.id())).routeTable().routeTableId();
        cleanup.addFirst(() -> ec2.deleteRouteTable(request -> request.routeTableId(table)));
        String association = ec2.associateRouteTable(request -> request.routeTableId(table).subnetId(here.subnet()))
                .associationId();
        cleanup.addFirst(() -> ec2.disassociateRouteTable(request -> request.associationId(association)));
        closed(near, far, "its subnet has a table of its own, without the route");
        closed(far, near, "its subnet has a table of its own, without the route");
    }

    /** First with every barrier, then with the router's alone. */
    @Test
    void theRouterLetsNothingCrossButPublicBlocksOfOneVpcAndServedNodes() {
        assumeTheHostLeavesBridgedIpv6Alone();
        Vpc here = vpc(ACCOUNT, "10.92");
        Vpc there = vpc(OTHER_ACCOUNT, "10.93");
        Vpc inPrivateScope = vpc(ACCOUNT, "10.94", "2600:1f18:ffff:a600::/56", "private");
        for (Vpc each : List.of(here, there, inPrivateScope)) {
            everyoneFrom(each, "::/0");
            internetRoute(each);
        }
        Member near = member(here, true, false);
        Member far = member(there, true, false);
        Member unexposed = member(inPrivateScope, true, false);
        Member itsNeighbor = member(inPrivateScope, true, false);
        Member node = member(there, true, true);
        Member itsNode = member(inPrivateScope, true, true);
        Member internal = member(there, true, true, false, true);
        for (Member each : List.of(near, far, unexposed, itsNeighbor)) {
            listen(each.helper(), each.ipv6Address());
        }
        for (Member each : List.of(node, itsNode, internal)) {
            listen(each.helper(), each.transportIpv6());
            boolean served = each != internal;
            routing.publishFrontendListeners(each.account(), REGION, each.eni(), each.helper(), Set.of(PORT),
                    each.transport(), served ? each.transportIpv6() : null);
        }
        String rules = output(execute(routerId(), "nft", "list", "chain", "inet", "floci_ipv6_router", "forward"));
        assertTrue(rules.contains("policy drop;"), rules);

        open(near, far);
        assertEquals(spelled(near.ipv6Address()), reaches(near, node));
        ends(TIMED_OUT, near, internal, "an internal load balancer of another VPC");
        ends(TIMED_OUT, near.helper(), internal.ipv6Address(), "by its address in its VPC neither");

        assertEquals(Set.of(here.ipv6Block(), there.ipv6Block()), permitted("crossing"));
        closed(near, unexposed, "a block of an IPAM pool in the private scope");
        closed(unexposed, near, "a block of an IPAM pool in the private scope");
        ends(TIMED_OUT, unexposed, node, "a private address has no way to another VPC's load balancer");
        assertEquals(spelled(unexposed.ipv6Address()), reaches(unexposed, itsNode), "but to one in its own VPC");
        open(unexposed, itsNeighbor);

        Member stranded = member(here, true, false, true, false);
        open(stranded, near);
        closed(stranded, far, "an instance whose router could not be made again after a restart keeps to its VPC");
        assertFalse(output(execute(stranded.helper(), "nft", "list", "table", "inet", "floci_vpc_routes")).contains("2000::/3"));

        // Without the instances' own rules the router alone keeps them apart.
        for (Member each : List.of(near, unexposed)) {
            output(execute(each.helper(), "nft", "delete", "table", "inet", "floci_vpc_routes"));
        }
        closed(near, unexposed, "at the router");
        closed(unexposed, near, "at the router");
        ends(TIMED_OUT, unexposed, node, "at the router");
        ends(TIMED_OUT, near, internal, "at the router");
        open(near, far);
    }

    @Test
    void theRouterForgetsABlockThatItsVpcLosesAndFollowsOneThatMoves() {
        assumeTheHostLeavesBridgedIpv6Alone();
        Vpc here = vpc(ACCOUNT, "10.95");
        Vpc there = vpc(OTHER_ACCOUNT, "10.96");
        for (Vpc each : List.of(here, there)) {
            everyoneFrom(each, "::/0");
            internetRoute(each);
        }
        Member near = member(here, true, false);
        Member far = member(there, true, false);
        listen(far.helper(), far.ipv6Address());
        open(near, far);

        String ofThere = network(there);
        joins(here, network(here), there.ipv6Block());
        // For longer than a second, after which the client sends again: no redirect may send it past the router then.
        ContainerExec.Result moved = request(near.helper(), far.ipv6Address(), PORT, "--connect-timeout", "1.6");
        assertEquals(TIMED_OUT, moved.exitCode(), "the other VPC's block is on another network: " + moved.summary());
        String way = output(execute(near.helper(), "ip", "-6", "route", "get", far.ipv6Address()));
        assertTrue(way.contains(" via fe80:ec2::1 "), way);
        joins(there, ofThere, there.ipv6Block());
        open(near, far);

        String third = ec2(ACCOUNT).createVpc(request -> request.cidrBlock("10.97.0.0/16")).vpc().vpcId();
        cleanup.addFirst(() -> ec2(ACCOUNT).deleteVpc(request -> request.vpcId(third)));
        String inside = there.ipv6Block().replace("/56", "/60");
        String overlapping = RequestScopes.callAs(ACCOUNT, REGION, () -> service.associateIpamIpv6CidrBlock(REGION, third,
                new VpcIpv6CidrBlockAssociation("vpc-cidr-assoc-0123456789abcdef0", inside, REGION)).getAssociationId());
        router.blocksChanged();
        assertEquals(Set.of(here.ipv6Block()), permitted("crossing"), "two VPCs have the other block");
        closed(near, far, "two VPCs have the block");
        joins(here, network(here), inside);
        ec2(ACCOUNT).disassociateVpcCidrBlock(request -> request.associationId(overlapping));
        router.blocksChanged();
        assertEquals("", output(execute(routerId(), "ip", "-6", "route", "show", inside)), "its route went with it");
        assertEquals(Set.of(here.ipv6Block(), there.ipv6Block()), permitted("crossing"));
        assertEquals(Set.of(here.ipv6Block(), there.ipv6Block()), permitted("vpcs"));
        open(near, far);

        listen(near.helper(), near.ipv6Address());
        Vpc rival = vpc(ACCOUNT, "10.101", inside, "public");
        everyoneFrom(rival, "::/0");
        internetRoute(rival);
        router.blocksChanged();
        Member twin = member(rival, true, false);
        listen(twin.helper(), twin.ipv6Address());
        for (List<Member> pair : List.of(List.of(near, far), List.of(near, twin), List.of(far, twin))) {
            closed(pair.getFirst(), pair.getLast(), "two VPCs have the block");
            closed(pair.getLast(), pair.getFirst(), "two VPCs have the block");
        }
        assertEquals(Set.of(here.ipv6Block()), permitted("crossing"));
    }

    @Test
    void theRouterForgetsTheBlocksOfANetworkThatIsRemoved() {
        assumeTheHostLeavesBridgedIpv6Alone();
        Vpc here = vpc(ACCOUNT, "10.102");
        Member near = member(here, true, false);
        Vpc brief = vpc(ACCOUNT, "10.98");
        Member last = member(brief, true, false);
        assertTrue(permitted("crossing").contains(brief.ipv6Block()));
        lifecycle.removeIfExistsStrict(last.helper());
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            firewall.unregister(last.eni());
            routing.unregister(ACCOUNT, REGION, last.eni());
        });
        RequestScopes.runAs(ACCOUNT, REGION, () -> networks.deleteVpcNetwork(ACCOUNT, REGION, brief.id()));
        assertEquals(Set.of(here.ipv6Block()), permitted("crossing"), "it left the network that was removed");
        Member neighbor = member(here, true, false);
        listen(neighbor.helper(), neighbor.ipv6Address());
        everyoneFrom(here, "::/0");
        open(near, neighbor);
    }

    /** Docker can be given a range of global addresses, which a route to the internet covers. */
    @Test
    void aGlobalRangeOfDockersStaysClosedButForTheNodesWithinReach() {
        assumeTheHostLeavesBridgedIpv6Alone();
        dockerNetwork("2001:db8");
        Vpc here = vpc(ACCOUNT, "10.99");
        Vpc there = vpc(OTHER_ACCOUNT, "10.100");
        for (Vpc each : List.of(here, there)) {
            everyoneFrom(each, "::/0");
            internetRoute(each);
        }
        Member near = member(here, true, false);
        Member node = member(there, true, true);
        Member later = member(there, true, true);
        String bystander = bystander(null);
        String bystanderAddress = docker.inspectContainerCmd(bystander).exec().getNetworkSettings().getNetworks()
                .get(control).getGlobalIPv6Address();
        listen(bystander, bystanderAddress);
        for (Member each : List.of(node, later)) {
            listen(each.helper(), each.transportIpv6());
        }
        ends(TIMED_OUT, near, node, "the node is not available yet");
        routing.publishFrontendListeners(OTHER_ACCOUNT, REGION, node.eni(), node.helper(), Set.of(PORT), node.transport(),
                node.transportIpv6());
        assertEquals(spelled(near.ipv6Address()), reaches(near, node), "the node answers from Docker's range");
        ends(TIMED_OUT, near, later, "another node is not available yet");
        ends(TIMED_OUT, near.helper(), bystanderAddress, "nothing else on the Docker network");
        ends(TIMED_OUT, near.helper(), hostAddress(), "nothing on the host");

        // The instance's own rules close the range before its route opens the rest.
        String egress = output(execute(near.helper(), "nft", "list", "chain", "inet", "floci_vpc_routes", "egress"));
        String range = docker.inspectNetworkCmd().withNetworkId(control).exec().getIpam().getConfig().stream()
                .map(Network.Ipam.Config::getSubnet).filter(subnet -> subnet.contains(":")).findFirst().orElseThrow();
        int closed = egress.indexOf("ip6 daddr " + CidrCanonicalizer.canonicalize(range).orElseThrow() + " counter");
        assertTrue(egress.indexOf(spelledShort(node.transportIpv6())) < closed, egress);
        assertTrue(closed > 0 && closed < egress.indexOf("ip6 saddr"), egress);

        routing.publishFrontendListeners(OTHER_ACCOUNT, REGION, later.eni(), later.helper(), Set.of(PORT), later.transport(),
                later.transportIpv6());
        assertEquals(spelled(near.ipv6Address()), reaches(near, later));
    }

    /** The router is opened and put on the Docker network, so that the instance's own rules alone decide. */
    @Test
    void anInstancesOwnRulesCloseAGlobalRangeOfDockersInBothDirections() {
        assumeTheHostLeavesBridgedIpv6Alone();
        dockerNetwork("2001:db8");
        Vpc here = vpc(ACCOUNT, "10.104");
        Vpc there = vpc(OTHER_ACCOUNT, "10.105");
        for (Vpc each : List.of(here, there)) {
            everyoneFrom(each, "::/0");
            internetRoute(each);
        }
        Member near = member(here, true, false);
        output(execute(routerId(), "sh", "-c", "nft flush chain inet floci_ipv6_router forward"
                + " && nft add chain inet floci_ipv6_router forward '{ policy accept; }'"
                + " && ip -6 route del blackhole default"));
        docker.connectToNetworkCmd().withContainerId(routerId()).withNetworkId(control).exec();
        cleanup.addFirst(() -> docker.disconnectFromNetworkCmd().withContainerId(routerId()).withNetworkId(control).withForce(true).exec());
        Member node = member(there, true, true);
        listen(near.helper(), near.ipv6Address());
        listen(node.helper(), node.transportIpv6());
        String bystander = bystander(null);
        String bystanderAddress = addressOnDocker(bystander);
        listen(bystander, bystanderAddress);
        output(execute(bystander, "ip", "-6", "route", "add", near.ipv6Address() + "/128", "via", addressOnDocker(routerId())));

        assertEquals(spelled(near.ipv6Address()), output(request(near.helper(), bystanderAddress)), "no node is there yet, so the packets have a way");
        assertEquals(spelled(bystanderAddress), output(request(bystander, near.ipv6Address())), "and back");
        talk(near, bystander, bystanderAddress);

        routing.publishFrontendListeners(OTHER_ACCOUNT, REGION, node.eni(), node.helper(), Set.of(PORT, PORT + 1), node.transport(),
                node.transportIpv6());
        ends(TIMED_OUT, near.helper(), bystanderAddress, "Docker's range is closed");
        ends(TIMED_OUT, bystander, near.ipv6Address(), "and closed to what comes from there");
        said(near, "closed");
        await().during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(4)).until(() -> !heard(near).contains("closed"));

        assertEquals(spelled(near.ipv6Address()), reaches(near, node));
        output(execute(node.helper(), "sh", "-c", "ip -6 route add \"$1/128\" via fe80:ec2::1 dev \"$(ip -o -4 addr show"
                + " | awk -v a=\"$2\" '{split($4, p, \"/\"); sub(/@.*/, \"\", $2); if (p[1] == a) print $2}')\" src \"$3\"",
                "opens-itself", near.ipv6Address(), node.privateAddress(), node.transportIpv6()));
        assertNotEquals(0, request(node.helper(), near.ipv6Address()).exitCode(), "a node answers and opens nothing");
        talk(near, node.helper(), node.transportIpv6());
        endsWithTheRoute(here, near);
    }

    private String addressOnDocker(String container) {
        return docker.inspectContainerCmd(container).exec().getNetworkSettings().getNetworks().get(control).getGlobalIPv6Address();
    }

    private void joins(Vpc vpc, String network, String block) {
        RequestScopes.runAs(vpc.account(), REGION, () -> router.join(REGION, vpc.subnet(), network, block));
    }

    /** The name of the VPC's Docker network, which is made if it isn't there. */
    private String network(Vpc vpc) {
        return RequestScopes.callAs(vpc.account(), REGION,
                () -> networks.networkNameFor(vpc.account(), REGION, vpc.id()).orElseThrow());
    }

    /** The elements of one of the router's sets. */
    private Set<String> permitted(String set) {
        String listed = output(execute(routerId(), "nft", "list", "set", "inet", "floci_ipv6_router", set))
                .replaceAll("\\s+", " ");
        return listed.contains("elements = {")
                ? Set.of(listed.replaceAll(".*elements = \\{ ([^}]*?) ?}.*", "$1").split(", ")) : Set.of();
    }

    private static String spelledShort(String address) {
        return CidrCanonicalizer.canonicalIpv6Address(address).orElseThrow();
    }

    /** What {@code client} sends on a connection that stands arrives only while {@code vpc} has its route. */
    private void endsWithTheRoute(Vpc vpc, Member client, Member server) {
        talk(client, server.helper(), server.ipv6Address());
        endsWithTheRoute(vpc, client);
    }

    /** A connection to an echo at {@code address} that stands, and on which {@link #said} speaks. */
    private void talk(Member client, String server, String address) {
        int port = PORT + 1;
        output(execute(server, "sh", "-c", """
                pkill -f "TCP6-LISTEN:$1," || true
                socat "TCP6-LISTEN:$1,bind=[$2],reuseaddr,fork" EXEC:cat >/tmp/echo.log 2>&1 &
                """, "echo", String.valueOf(port), address));
        await().atMost(Duration.ofSeconds(5)).until(() ->
                execute(server, "ss", "-H", "-lnt").stdout().contains(":" + port + " "));
        output(execute(client.helper(), "sh", "-c", """
                rm -f /tmp/say /tmp/heard; touch /tmp/say
                (tail -f /tmp/say | socat - "TCP6:[$2]:$1" >/tmp/heard 2>/tmp/heard.log) &
                """, "talk", String.valueOf(port), address));
        said(client, "before");
        await().atMost(Duration.ofSeconds(5)).until(() -> heard(client).contains("before"));
    }

    private void endsWithTheRoute(Vpc vpc, Member client) {
        ec2(vpc.account()).deleteRoute(request -> request.routeTableId(vpc.table()).destinationIpv6CidrBlock("::/0"));
        said(client, "without");
        await().during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(4)).until(() -> !heard(client).contains("without"));
        ec2(vpc.account()).createRoute(request -> request.routeTableId(vpc.table()).destinationIpv6CidrBlock("::/0")
                .gatewayId(vpc.gateway()));
        await().atMost(Duration.ofSeconds(20)).until(() -> heard(client).contains("without"));
    }

    private void datagram(Member client, Member server, String word) {
        output(execute(client.helper(), "sh", "-c", "echo \"$3\" | socat -u - \"UDP6-SENDTO:[$2]:$1\"", "datagram",
                String.valueOf(PORT), server.ipv6Address(), word));
    }

    private String datagrams(Member server) {
        return output(execute(server.helper(), "cat", "/tmp/datagrams"));
    }

    private void said(Member client, String word) {
        output(execute(client.helper(), "sh", "-c", "echo \"$1\" >> /tmp/say", "say", word));
    }

    private String heard(Member client) {
        return output(execute(client.helper(), "cat", "/tmp/heard"));
    }

    private void open(Member client, Member server) {
        assertEquals(spelled(client.ipv6Address()), output(request(client.helper(), server.ipv6Address())));
    }

    private void closed(Member client, Member server, String why) {
        ends(TIMED_OUT, client.helper(), server.ipv6Address(), why);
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
        Vpc other = vpc(OTHER_ACCOUNT, "10.103");
        for (Vpc each : List.of(own, other)) {
            everyoneFrom(each, "::/0");
            internetRoute(each);
        }
        Member near = member(own, true, false);
        Member far = member(other, true, false);
        String left = routerId();
        // As an older version made it: no last rule, and accept as its policy.
        output(execute(left, "sh", "-c", "nft flush chain inet floci_ipv6_router forward"
                + " && nft add chain inet floci_ipv6_router forward '{ policy accept; }'"));
        talk(near, far.helper(), far.ipv6Address());
        router = newRouter();

        Member node = member(own, true, true);
        Member guest = member(own, true, false);
        listen(node.helper(), node.transportIpv6());
        routing.publishFrontendListeners(ACCOUNT, REGION, node.eni(), node.helper(), Set.of(PORT), node.transport(),
                node.transportIpv6());

        assertNotEquals(left, routerId());
        assertTrue(output(execute(routerId(), "nft", "list", "chain", "inet", "floci_ipv6_router", "forward")).contains("policy drop;"));
        // A guest that starts again joins its network; here the other two do so without a restart.
        joins(own, network(own), own.ipv6Block());
        joins(other, network(other), other.ipv6Block());
        said(near, "after");
        await().atMost(Duration.ofSeconds(20)).until(() -> heard(near).contains("after"));
        assertEquals(spelled(guest.ipv6Address()), reaches(guest, node));
    }

    /** As with a kernel or an nft that does not know one of its expressions. */
    @Test
    void aRouterWhoseRulesAreRefusedIsRemovedAndTheNextGuestStartsAnother() {
        Vpc own = vpc(ACCOUNT, "10.104");
        AtomicInteger started = new AtomicInteger();
        ContainerLifecycleManager refusingAtFirst = mock(ContainerLifecycleManager.class, delegatesTo(lifecycle));
        doAnswer(start -> {
            ContainerLifecycleManager.ContainerInfo info = lifecycle.createAndStart(start.getArgument(0));
            if (started.incrementAndGet() == 1) {
                output(execute(info.containerId(), "sh", "-c", """
                        set -eu
                        nft=$(command -v nft)
                        mv "$nft" "$nft.known"
                        printf '#!/bin/sh\nsed "s/fib saddr/unknown saddr/" | "%s" "$@"\n' "$nft.known" > "$nft"
                        chmod +x "$nft"
                        """));
            }
            return info;
        }).when(refusingAtFirst).createAndStart(any(ContainerSpec.class));
        router = newRouter(refusingAtFirst);

        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> member(own, true, false));
        assertEquals(List.of(), routers().stream().map(Container::getId).toList(), "no router without its rules");
        assertTrue(refused.getMessage().contains("syntax error"), refused.getMessage());

        member(own, true, false);
        assertEquals(2, started.get());
        String rules = output(execute(routerId(), "nft", "list", "table", "inet", "floci_ipv6_router"));
        assertTrue(rules.contains("policy drop;") && rules.contains("fib saddr . iif oif missing"), rules);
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
        return vpc(account, prefix, null, null);
    }

    /** With {@code ipamBlock} as its IPv6 block, one of an IPAM pool in the scope {@code scope}, unless that is null. */
    private Vpc vpc(String account, String prefix, String ipamBlock, String scope) {
        Ec2Client ec2 = ec2(account);
        software.amazon.awssdk.services.ec2.model.Vpc created = ec2.createVpc(request -> request
                .cidrBlock(prefix + ".0.0/16").amazonProvidedIpv6CidrBlock(ipamBlock == null)).vpc();
        String vpc = created.vpcId();
        cleanup.addFirst(() -> ec2.deleteVpc(request -> request.vpcId(vpc)));
        if (ipamBlock != null) {
            VpcIpv6CidrBlockAssociation association = new VpcIpv6CidrBlockAssociation(
                    "vpc-cidr-assoc-0123456789abcdef1", ipamBlock, REGION);
            association.setIpv6AddressAttribute(scope);
            RequestScopes.runAs(account, REGION, () -> service.associateIpamIpv6CidrBlock(REGION, vpc, association));
        }
        String block = ec2.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock();
        String subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock(prefix + ".1.0/24")
                .ipv6CidrBlock(block.replaceFirst("/\\d+$", "/64"))).subnet().subnetId();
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
        return member(vpc, ipv6, node, true, true);
    }

    /**
     * A {@code node} is one of an internet-facing load balancer, or else of an internal one, which nobody serves. Without
     * {@code restored} its policy says that it has no IPv6 in its VPC.
     */
    private Member member(Vpc vpc, boolean ipv6, boolean node, boolean internetFacing, boolean restored) {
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
                    List.of(), false, Set.of(address), List.of(), Map.of(), node && internetFacing, ipv6 && restored), helper, Map.of());
            if (node && internetFacing) {
                assertTrue(router.serve(REGION, vpc.subnet(), network, helper, address,
                        namespace.transportIpv6Address()));
            } else if (ipv6 && !node) {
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
                .withHostConfig(HostConfig.newHostConfig().withNetworkMode(control).withCapAdd(Capability.NET_ADMIN))
                .withEntrypoint("sleep").withCmd("300").withLabels(Map.of(
                        ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                        ContainerStorageHelper.SERVICE_LABEL, SERVICE)).exec().getId();
        cleanup.addFirst(() -> lifecycle.removeIfExistsStrict(id));
        docker.startContainerCmd(id).exec();
        return id;
    }

    private String routerId() {
        return routers().getFirst().getId();
    }

    private List<Container> routers() {
        return docker.listContainersCmd().withShowAll(true).withLabelFilter(Map.of(Ec2Ipv6VpcRouter.LABEL, "true",
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config))).exec();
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
