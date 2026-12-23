package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.TestImages;
import io.floci.aws.testing.VpcWorkloads;
import io.floci.aws.testing.VpcWorkloads.Workload;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.elasticache.ElastiCacheClient;
import software.amazon.awssdk.services.elasticache.model.ReplicationGroupNotFoundException;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ActionTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerTypeEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ProtocolEnum;
import software.amazon.awssdk.utils.SdkAutoCloseable;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An internal load balancer and an ElastiCache group in a VPC, which Floci serves on its own address, are reached from
 * that VPC and from one peered with it whose routes and theirs lead both ways, and from no other VPC: not from one
 * that isn't routed there, nor from one that is only peered with the peer. It makes no difference whether a workload
 * dials from its address in its VPC or from one on the network Floci's containers share.
 *
 * <p>The VPCs, connections, routes and resources are made through the AWS APIs, across two accounts and Regions; the
 * workloads are stand-ins on each VPC's Docker network ({@link VpcWorkloads}). An internet-facing load balancer on the
 * internal one's port answers the workloads refused, so what refused them is Floci and not the way to it.
 */
@QuarkusTest
@TestProfile(VpcListenersDockerNightlyIntegrationTest.Profile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class VpcListenersDockerNightlyIntegrationTest {

    private static final String NAMESPACE = "vpc-listeners-it";

    /** A live load balancer data plane, and Docker-backed VPC networks under a namespace of their own. */
    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.ec2.mock", "false",
                    "floci.services.ec2.vpc-networks.enabled", "true",
                    "floci.services.elbv2.mock", "false",
                    "floci.network.security-group-enforcement.enabled", "false",
                    "floci.docker.resource-namespace", NAMESPACE);
        }
    }

    private static final String CALLER = "000000000000";
    private static final String OWNER = "111111111111";
    private static final String CALLER_REGION = "us-east-1";
    private static final String OWNER_REGION = "eu-west-1";
    private static final String CIDR_A = "10.184.0.0/16";
    private static final String CIDR_B = "10.185.0.0/16";
    private static final String CIDR_C = "10.186.0.0/16";

    @TestHTTPResource("/")
    URI endpoint;
    @Inject Ec2Service ec2;
    @Inject VpcNetworkManager networks;
    @Inject SecurityGroupFirewallManager firewall;
    @Inject ContainerLifecycleManager lifecycle;
    @Inject ContainerBuilder builder;
    @Inject DockerBridgeAddress dockerBridge;
    @Inject DockerClient docker;

    private final String suffix = UUID.randomUUID().toString().substring(0, 6);
    private final List<Runnable> cleanup = new ArrayList<>();
    private VpcWorkloads workloads;
    /** Where the containers on a Linux host reach Floci. */
    private String floci;
    private int balancerPort;
    private int cachePort;
    private String internalName;
    private String publicName;

    @BeforeEach
    void setUp() {
        DockerAvailability.assumeLinuxDocker(docker);
        floci = dockerBridge.resolve().orElseThrow();
        workloads = new VpcWorkloads(ec2, networks, firewall, lifecycle, builder, docker, "floci-vpc-listeners-it-",
                NAMESPACE);
    }

    /** Resources, then the connections, subnets and VPCs, each with its network, in the reverse order of creation. */
    @AfterEach
    void cleanUp() {
        if (workloads != null) {
            workloads.removeAll();
        }
        for (Runnable step : cleanup.reversed()) {
            try {
                step.run();
            } catch (RuntimeException ignored) {
                // Best effort: what a failed assertion left half-made is in this test's resource namespace.
            }
        }
    }

    @Test
    void aVpcsListenersAreReachedFromItAndTheVpcsRoutedToItAlone() throws Exception {
        Ec2Client caller = client(Ec2Client.builder(), CALLER, CALLER_REGION);
        Ec2Client owner = client(Ec2Client.builder(), OWNER, OWNER_REGION);
        ElasticLoadBalancingV2Client elb = client(ElasticLoadBalancingV2Client.builder(), OWNER, OWNER_REGION);
        ElastiCacheClient cache = client(ElastiCacheClient.builder(), OWNER, OWNER_REGION);
        String vpcA = vpc(caller, CIDR_A);
        String subnetA = subnet(caller, vpcA, "10.184.1.0/24", CALLER_REGION + "a");
        String vpcB = vpc(owner, CIDR_B);
        List<String> subnetsB = List.of(subnet(owner, vpcB, "10.185.1.0/24", OWNER_REGION + "a"),
                subnet(owner, vpcB, "10.185.2.0/24", OWNER_REGION + "b"));
        String vpcC = vpc(caller, CIDR_C);
        String subnetC = subnet(caller, vpcC, "10.186.1.0/24", CALLER_REGION + "a");
        serve(owner, elb, cache, vpcB, subnetsB);

        Workload a = workloads.start("a-" + suffix, CALLER, CALLER_REGION, vpcA, subnetA);
        Workload b = workloads.start("b-" + suffix, OWNER, OWNER_REGION, vpcB, subnetsB.getFirst());
        Workload c = workloads.start("c-" + suffix, CALLER, CALLER_REGION, vpcC, subnetC);
        // On the shared network alone, as a function in a VPC is: only what Floci says of it tells its VPC.
        Workload sharedA = shared("shared-a-" + suffix, spec -> spec.inVpc(
                new VpcNetworkOwner(CALLER, CALLER_REGION, vpcA)));
        Workload sharedC = shared("shared-c-" + suffix, spec -> spec.inVpc(
                new VpcNetworkOwner(CALLER, CALLER_REGION, vpcC)));
        Workload inNoVpc = shared("shared-none-" + suffix, ContainerBuilder.Builder::inNoVpc);
        Workload untold = shared("shared-untold-" + suffix, spec -> spec);
        for (Workload workload : List.of(a, b, c)) {
            assertNotEquals(workload.address(), workloads.dialsFrom(workload, floci), "its second address");
        }

        await("the listeners answer their own VPC").atMost(Duration.ofMinutes(2))
                .pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> reaches(b, "a workload in the resources' own VPC"));
        reaches(inNoVpc, "a workload in no VPC");
        refused(untold, "a workload whose VPC is not told");
        refused(a, "A before it is peered");
        refused(sharedA, "A before it is peered, on the shared network alone");

        String pcxAb = caller.createVpcPeeringConnection(r -> r.vpcId(vpcA).peerVpcId(vpcB).peerOwnerId(OWNER)
                .peerRegion(OWNER_REGION)).vpcPeeringConnection().vpcPeeringConnectionId();
        cleanup.add(() -> caller.deleteVpcPeeringConnection(r -> r.vpcPeeringConnectionId(pcxAb)));
        owner.acceptVpcPeeringConnection(r -> r.vpcPeeringConnectionId(pcxAb));
        String mainA = VpcWorkloads.mainTable(caller, vpcA);
        caller.createRoute(r -> r.routeTableId(mainA).destinationCidrBlock(CIDR_B).vpcPeeringConnectionId(pcxAb));
        refused(a, "A without the route back");
        String mainB = VpcWorkloads.mainTable(owner, vpcB);
        owner.createRoute(r -> r.routeTableId(mainB).destinationCidrBlock(CIDR_A).vpcPeeringConnectionId(pcxAb));
        reaches(a, "A, routed both ways");
        reaches(sharedA, "A, routed both ways, on the shared network alone");
        refused(c, "C, which is not routed");
        refused(sharedC, "C, which is not routed, on the shared network alone");

        // C's way to B through its peering with A, which AWS does not route.
        String pcxAc = caller.createVpcPeeringConnection(r -> r.vpcId(vpcA).peerVpcId(vpcC))
                .vpcPeeringConnection().vpcPeeringConnectionId();
        cleanup.add(() -> caller.deleteVpcPeeringConnection(r -> r.vpcPeeringConnectionId(pcxAc)));
        caller.acceptVpcPeeringConnection(r -> r.vpcPeeringConnectionId(pcxAc));
        caller.createRoute(r -> r.routeTableId(mainA).destinationCidrBlock(CIDR_C).vpcPeeringConnectionId(pcxAc));
        String mainC = VpcWorkloads.mainTable(caller, vpcC);
        for (String cidr : List.of(CIDR_A, CIDR_B)) {
            caller.createRoute(r -> r.routeTableId(mainC).destinationCidrBlock(cidr)
                    .vpcPeeringConnectionId(pcxAc));
        }
        owner.createRoute(r -> r.routeTableId(mainB).destinationCidrBlock(CIDR_C).vpcPeeringConnectionId(pcxAb));
        refused(c, "C through A");
        refused(sharedC, "C through A, on the shared network alone");

        // The same from each workload's address in its VPC.
        for (Workload workload : List.of(a, b, c)) {
            workloads.leaveSharedNetworks(workload);
            assertEquals(workload.address(), workloads.dialsFrom(workload, floci), "its address in its VPC");
        }
        reaches(a, "A from its own address");
        reaches(b, "B from its own address");
        refused(c, "C from its own address");

        // A route table of the subnets' own replaces the main one, whose route back no longer counts.
        String ownB = owner.createRouteTable(r -> r.vpcId(vpcB)).routeTable().routeTableId();
        cleanup.add(() -> owner.deleteRouteTable(r -> r.routeTableId(ownB)));
        for (String subnet : subnetsB) {
            String association = owner.associateRouteTable(r -> r.routeTableId(ownB).subnetId(subnet))
                    .associationId();
            cleanup.add(() -> owner.disassociateRouteTable(r -> r.associationId(association)));
        }
        refused(a, "A with the route back on the main table alone");
        owner.createRoute(r -> r.routeTableId(ownB).destinationCidrBlock(CIDR_A).vpcPeeringConnectionId(pcxAb));
        reaches(a, "A with the route back on the subnets' table");
        owner.deleteRoute(r -> r.routeTableId(ownB).destinationCidrBlock(CIDR_A));
        refused(a, "A after the route back is deleted");
        reaches(b, "B whatever its routes");
        ec2.awaitRouterUpdates();
    }

    /**
     * What a server behind a port Docker publishes sees of its clients: the gateway of its own network, for a workload
     * in a VPC and one on the default bridge that dial this host's address, as for this host. A Floci in a container
     * sees the same through its published ports, so its listeners cannot tell such a workload from a client on this
     * host, and admit both.
     */
    @Test
    void aPublishedPortsServerSeesItsNetworksGatewayWhicheverClientDialsIt() throws Exception {
        Ec2Client caller = client(Ec2Client.builder(), CALLER, CALLER_REGION);
        String vpc = vpc(caller, CIDR_A);
        Workload workload = workloads.start("published-" + suffix, CALLER, CALLER_REGION, vpc,
                subnet(caller, vpc, "10.184.1.0/24", CALLER_REGION + "a"));
        workloads.leaveSharedNetworks(workload);
        Workload shared = shared("published-shared-" + suffix, ContainerBuilder.Builder::inNoVpc);

        // The server's own network, with its port on the addresses only this host and its containers reach.
        String network = "floci-vpc-listeners-it-" + suffix;
        docker.createNetworkCmd().withName(network).exec();
        cleanup.add(() -> docker.removeNetworkCmd(network).exec());
        ExposedPort served = ExposedPort.tcp(8080);
        String server = docker.createContainerCmd(TestImages.BUSYBOX).withEntrypoint("sh", "-c")
                .withCmd(VpcWorkloads.SERVE_CLIENT_ADDRESS).withExposedPorts(served)
                .withHostConfig(HostConfig.newHostConfig().withNetworkMode(network).withPortBindings(
                        new PortBinding(Ports.Binding.bindIp("127.0.0.1"), served),
                        new PortBinding(Ports.Binding.bindIp(floci), served)))
                .exec().getId();
        cleanup.add(() -> docker.removeContainerCmd(server).withForce(true).exec());
        docker.startContainerCmd(server).exec();
        InspectContainerResponse running = docker.inspectContainerCmd(server).exec();
        String gateway = running.getNetworkSettings().getNetworks().get(network).getGateway();
        Ports.Binding[] bindings = running.getNetworkSettings().getPorts().getBindings().get(served);

        String loopback = seenFromThisHost("127.0.0.1", bindings);
        String host = seenFromThisHost(floci, bindings);
        String url = "wget -q -T 5 -O - http://" + floci + ":" + port(floci, bindings) + "/cgi-bin/addr";
        Map<String, String> seen = Map.of("this host, at 127.0.0.1", loopback,
                "this host, at the bridge address", host,
                "a workload in a VPC", VpcWorkloads.seen(workloads.run(workload, url)),
                "a workload on the default bridge", VpcWorkloads.seen(workloads.run(shared, url)));
        assertTrue(seen.values().stream().allMatch(gateway::equals),
                "the gateway is " + gateway + ", and the server saw " + seen);
    }

    /** An internal and an internet-facing load balancer on one port, and an ElastiCache group, in {@code vpc}. */
    private void serve(Ec2Client owner, ElasticLoadBalancingV2Client elb, ElastiCacheClient cache, String vpc,
                       List<String> subnets) throws Exception {
        String gateway = owner.createInternetGateway().internetGateway().internetGatewayId();
        cleanup.add(() -> owner.deleteInternetGateway(r -> r.internetGatewayId(gateway)));
        owner.attachInternetGateway(r -> r.internetGatewayId(gateway).vpcId(vpc));
        cleanup.add(() -> owner.detachInternetGateway(r -> r.internetGatewayId(gateway).vpcId(vpc)));
        balancerPort = FreePorts.anyInterfacePort();
        internalName = balancer(elb, "internal", subnets);
        publicName = balancer(elb, "internet-facing", subnets);

        String group = "vpc-listeners-" + suffix;
        cache.createCacheSubnetGroup(r -> r.cacheSubnetGroupName(group).cacheSubnetGroupDescription("nightly")
                .subnetIds(subnets));
        cleanup.add(() -> cache.deleteCacheSubnetGroup(r -> r.cacheSubnetGroupName(group)));
        cache.createReplicationGroup(r -> r.replicationGroupId(group).replicationGroupDescription("nightly")
                .engine("valkey").cacheNodeType("cache.t4g.micro").numCacheClusters(1).cacheSubnetGroupName(group)
                .transitEncryptionEnabled(false));
        cleanup.add(() -> {
            cache.deleteReplicationGroup(r -> r.replicationGroupId(group));
            await().atMost(Duration.ofMinutes(1)).until(() -> {
                try {
                    return cache.describeReplicationGroups(r -> r.replicationGroupId(group)).replicationGroups()
                            .isEmpty();
                } catch (ReplicationGroupNotFoundException gone) {
                    return true;
                }
            });
        });
        cachePort = cache.describeReplicationGroups(r -> r.replicationGroupId(group)).replicationGroups().getFirst()
                .nodeGroups().getFirst().primaryEndpoint().port();
    }

    /** The DNS name of a load balancer of {@code scheme} that answers every request with its scheme. */
    private String balancer(ElasticLoadBalancingV2Client elb, String scheme, List<String> subnets) {
        LoadBalancer balancer = elb.createLoadBalancer(r -> r.name("alb-" + scheme + "-" + suffix)
                .type(LoadBalancerTypeEnum.APPLICATION).scheme(scheme).subnets(subnets)).loadBalancers().getFirst();
        cleanup.add(() -> elb.deleteLoadBalancer(r -> r.loadBalancerArn(balancer.loadBalancerArn())));
        elb.createListener(r -> r.loadBalancerArn(balancer.loadBalancerArn()).protocol(ProtocolEnum.HTTP)
                .port(balancerPort).defaultActions(a -> a.type(ActionTypeEnum.FIXED_RESPONSE)
                        .fixedResponseConfig(f -> f.statusCode("200").contentType("text/plain").messageBody(scheme))));
        return balancer.dnsName();
    }

    private void reaches(Workload workload, String who) {
        ContainerExec.Result balancer = request(workload, internalName);
        assertEquals("internal", balancer.stdout().trim(), who + ": " + balancer.summary());
        ContainerExec.Result cache = ping(workload);
        assertEquals("+PONG", cache.stdout().trim(), who + ": " + cache.summary());
    }

    private void refused(Workload workload, String who) {
        ContainerExec.Result balancer = request(workload, internalName);
        assertEquals("", balancer.stdout().trim(), who + ": " + balancer.summary());
        assertNotEquals(0, balancer.exitCode(), who + ": " + balancer.summary());
        ContainerExec.Result cache = ping(workload);
        assertEquals("", cache.stdout().trim(), who + ": " + cache.summary());
        // The way there is open: the same port answers for the internet-facing load balancer.
        ContainerExec.Result open = request(workload, publicName);
        assertEquals("internet-facing", open.stdout().trim(), who + ": " + open.summary());
    }

    private ContainerExec.Result request(Workload workload, String host) {
        return workloads.run(workload, "wget -q -T 5 -O - --header 'Host: " + host + "' http://" + floci + ":"
                + balancerPort + "/");
    }

    /**
     * Asks the cache, holding the connection open for its answer. The command is an array, as clients send it: Floci's
     * proxy closes a connection that opens with an inline one, which would look like a refusal.
     */
    private ContainerExec.Result ping(Workload workload) {
        return workloads.run(workload, "(printf '*1\\r\\n$4\\r\\nPING\\r\\n'; sleep 2) | nc -w 5 " + floci + " "
                + cachePort);
    }

    /** A workload on the network Floci's containers share alone, of which {@code placed} says where it is. */
    private Workload shared(String name, UnaryOperator<ContainerBuilder.Builder> placed) {
        String container = lifecycle.createAndStart(placed.apply(builder.newContainer(TestImages.BUSYBOX)
                .withName("floci-vpc-listeners-it-" + name).withEntrypoint(List.of("tail")))
                .withCmd(List.of("-f", "/dev/null")).build()).containerId();
        cleanup.add(() -> lifecycle.removeIfExists(container));
        return new Workload(container, null, null, null, null, null);
    }

    /** A client whose last use is the cleanup's. */
    private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkAutoCloseable> C client(
            B builder, String account, String region) {
        C client = AwsTestClients.create(builder, account, Region.of(region), endpoint);
        cleanup.add(client::close);
        return client;
    }

    private String vpc(Ec2Client client, String cidr) {
        String vpc = client.createVpc(r -> r.cidrBlock(cidr)).vpc().vpcId();
        cleanup.add(() -> client.deleteVpc(r -> r.vpcId(vpc)));
        return vpc;
    }

    private String subnet(Ec2Client client, String vpc, String cidr, String zone) {
        String subnet = client.createSubnet(r -> r.vpcId(vpc).cidrBlock(cidr).availabilityZone(zone)).subnet()
                .subnetId();
        cleanup.add(() -> client.deleteSubnet(r -> r.subnetId(subnet)));
        return subnet;
    }

    /** The address the server saw of this host, once it answered at {@code address}. */
    private static String seenFromThisHost(String address, Ports.Binding[] bindings) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://" + address + ":" + port(address, bindings)
                + "/cgi-bin/addr")).timeout(Duration.ofSeconds(5)).build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> answer = await("the published port answers at " + address)
                    .atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200)).ignoreExceptions()
                    .until(() -> client.send(request, HttpResponse.BodyHandlers.ofString()),
                            response -> response.statusCode() == 200);
            return VpcWorkloads.seen(answer.body());
        }
    }

    private static String port(String address, Ports.Binding[] bindings) {
        for (Ports.Binding binding : bindings) {
            if (address.equals(binding.getHostIp())) {
                return binding.getHostPortSpec();
            }
        }
        throw new AssertionError("Docker published no port on " + address);
    }
}
