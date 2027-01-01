package io.floci.aws.services.elbv2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateNetworkCmd;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.Ec2PublicPeerPacketIntegrationTest;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testutil.FreePorts;
import io.floci.core.docker.ContainerExec;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** An internet-facing load balancer whose address type changes while it runs, on a Docker network that has IPv6. */
@QuarkusTest
@TestProfile(ElbV2NodeAddressTypeDockerIntegrationTest.GuestIpv6.class)
@QuarkusTestResource(value = ElbV2NodeAddressTypeDockerIntegrationTest.Ipv6Network.class,
        restrictToAnnotatedClass = true)
@Timeout(300)
class ElbV2NodeAddressTypeDockerIntegrationTest {
    public static class GuestIpv6 implements QuarkusTestProfile {
        private static final String NAMESPACE = "elbv2-address-type-" + UUID.randomUUID();

        @Override
        public Map<String, String> getConfigOverrides() {
            int httpsPort;
            try {
                httpsPort = FreePorts.anyInterfacePort();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return Map.ofEntries(Map.entry("floci.services.ec2.mock", "false"),
                    Map.entry("floci.services.elbv2.mock", "false"),
                    Map.entry("floci.services.ec2.guest-ipv6", "true"),
                    Map.entry("floci.services.ec2.vpc-networks.enabled", "true"),
                    Map.entry("floci.services.ec2.aws-faithful-private-ip", "true"),
                    Map.entry("floci.network.security-group-enforcement.enabled", "true"),
                    Map.entry("floci.network.vpc-routing.enabled", "true"),
                    Map.entry("floci.tls.enabled", "true"),
                    Map.entry("floci.tls.https-port", String.valueOf(httpsPort)),
                    Map.entry("floci.docker.resource-namespace", NAMESPACE));
        }
    }

    public static class Ipv6Network extends Ec2PublicPeerPacketIntegrationTest.ControlNetwork {
        @Override
        protected CreateNetworkCmd network(CreateNetworkCmd create) {
            int random = UUID.randomUUID().hashCode();
            return create.withEnableIpv6(true).withIpam(new Network.Ipam().withConfig(new Network.Ipam.Config()
                    .withSubnet("fd5b:%x:%x::/64".formatted(random & 0xffff, random >>> 16))));
        }
    }

    @Inject EmulatorConfig config;
    @Inject DockerClient docker;
    @TestHTTPResource("/") URI endpoint;
    private final Deque<Executable> cleanup = new ArrayDeque<>();

    @AfterEach
    void deleteOwnedResources() {
        assertAll("Load balancer, VPC and client", cleanup);
    }

    @Test
    void aRunningLoadBalancerGetsIpv6WithDualstackAloneAndAnswersOverIpv4Throughout() {
        Balancer served = balancer("address-type");
        ElasticLoadBalancingV2Client elb = served.elb();
        String balancer = served.arn();
        String client = served.client();

        List<String> before = answering(balancer, client);
        for (String node : before) {
            assertEquals("", interfaces(node), "no IPv6 at all, link-local addresses included");
        }

        elb.setIpAddressType(r -> r.loadBalancerArn(balancer).ipAddressType("dualstack"));

        for (String node : answering(balancer, client)) {
            assertNotEquals("", interfaces(node));
            assertEquals("answered", request(client, "[" + onDocker(node).getGlobalIPv6Address() + "]"));
        }

        elb.setIpAddressType(r -> r.loadBalancerArn(balancer).ipAddressType("ipv4"));

        answering(balancer, client);
    }

    /**
     * Catches: a node with a listener whose helper Floci stopped, as it took no rules, and that never gets another one.
     * A paused container stands for a helper that takes none.
     */
    @Test
    void aNodeWhoseHelperTakesNoRulesIsStoppedAndAnotherAnswersInItsPlace() throws Exception {
        Balancer served = balancer("stopped-node");
        List<String> before = answering(served.arn(), served.client());
        String lost = before.getFirst();
        docker.pauseContainerCmd(lost).exec();

        // The call that meets the paused node may answer with its error.
        CompletableFuture.runAsync(() -> served.ec2().authorizeSecurityGroupIngress(r -> r.groupId(served.group())
                        .ipPermissions(permission -> permission.ipProtocol("tcp").fromPort(81).toPort(81)
                                .ipRanges(range -> range.cidrIp("0.0.0.0/0")))))
                .handle((answer, refused) -> refused).get(90, TimeUnit.SECONDS);

        await().atMost(Duration.ofSeconds(60)).until(() -> nodes(served.arn()).size() == 2
                && !nodes(served.arn()).contains(lost));
        List<String> after = answering(served.arn(), served.client());
        assertTrue(after.contains(before.getLast()), "the other zone keeps its own");
    }

    private record Balancer(Ec2Client ec2, ElasticLoadBalancingV2Client elb, String arn, String group, String client) {}

    /** An internet-facing load balancer in two zones that answers everyone on port 80, and a client for its nodes. */
    private Balancer balancer(String name) {
        assumeTrue(DockerAvailability.answers(docker), "Docker is required for a load balancer's nodes");
        StaticCredentialsProvider credentials =
                StaticCredentialsProvider.create(AwsBasicCredentials.create("111111111111", "test"));
        Ec2Client ec2 = Ec2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(credentials).httpClientBuilder(UrlConnectionHttpClient.builder()).build();
        cleanup.addFirst(ec2::close);
        ElasticLoadBalancingV2Client elb = ElasticLoadBalancingV2Client.builder().endpointOverride(endpoint)
                .region(Region.US_EAST_1).credentialsProvider(credentials)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(90))).build();
        cleanup.addFirst(elb::close);
        String vpc = ec2.createVpc(r -> r.cidrBlock("10.94.0.0/16").amazonProvidedIpv6CidrBlock(true)).vpc().vpcId();
        cleanup.addFirst(() -> ec2.deleteVpc(r -> r.vpcId(vpc)));
        String block = ec2.describeVpcs(r -> r.vpcIds(vpc)).vpcs().getFirst().ipv6CidrBlockAssociationSet().getFirst()
                .ipv6CidrBlock();
        List<String> subnets = List.of(subnet(ec2, vpc, 1, block), subnet(ec2, vpc, 2, block));
        String gateway = ec2.createInternetGateway().internetGateway().internetGatewayId();
        cleanup.addFirst(() -> ec2.deleteInternetGateway(r -> r.internetGatewayId(gateway)));
        ec2.attachInternetGateway(r -> r.internetGatewayId(gateway).vpcId(vpc));
        cleanup.addFirst(() -> ec2.detachInternetGateway(r -> r.internetGatewayId(gateway).vpcId(vpc)));
        String table = ec2.describeRouteTables(r -> r.filters(f -> f.name("vpc-id").values(vpc))).routeTables()
                .getFirst().routeTableId();
        ec2.createRoute(r -> r.routeTableId(table).destinationCidrBlock("0.0.0.0/0").gatewayId(gateway));
        ec2.createRoute(r -> r.routeTableId(table).destinationIpv6CidrBlock("::/0").gatewayId(gateway));
        cleanup.addFirst(() -> ec2.deleteRoute(r -> r.routeTableId(table).destinationCidrBlock("0.0.0.0/0")));
        cleanup.addFirst(() -> ec2.deleteRoute(r -> r.routeTableId(table).destinationIpv6CidrBlock("::/0")));
        String group = ec2.createSecurityGroup(r -> r.vpcId(vpc).groupName("everyone").description("Address type"))
                .groupId();
        cleanup.addFirst(() -> ec2.deleteSecurityGroup(r -> r.groupId(group)));
        ec2.authorizeSecurityGroupIngress(r -> r.groupId(group).ipPermissions(permission -> permission.ipProtocol("tcp")
                .fromPort(80).toPort(80).ipRanges(range -> range.cidrIp("0.0.0.0/0"))
                .ipv6Ranges(range -> range.cidrIpv6("::/0"))));
        String balancer = elb.createLoadBalancer(r -> r.name(name).type("application")
                .scheme("internet-facing").ipAddressType("ipv4").subnets(subnets).securityGroups(group))
                .loadBalancers().getFirst().loadBalancerArn();
        // The answer doesn't wait for the network.
        cleanup.addFirst(() -> await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertEquals(List.of(),
                ec2.describeNetworkInterfaces(r -> r.filters(f -> f.name("vpc-id").values(vpc))).networkInterfaces())));
        cleanup.addFirst(() -> elb.deleteLoadBalancer(r -> r.loadBalancerArn(balancer)));
        elb.createListener(r -> r.loadBalancerArn(balancer).protocol("HTTP").port(80).defaultActions(action -> action
                .type("fixed-response").fixedResponseConfig(fixed -> fixed.statusCode("200").messageBody("answered"))));
        // The first node brings the image that the client has, too.
        await().atMost(Duration.ofSeconds(60)).until(() -> nodes(balancer).size() == 2);
        return new Balancer(ec2, elb, balancer, group, client());
    }

    /** The load balancer's two nodes, once each answers over IPv4. */
    private List<String> answering(String balancer, String client) {
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            List<String> nodes = nodes(balancer);
            assertEquals(2, nodes.size());
            for (String node : nodes) {
                assertEquals("answered", request(client, onDocker(node).getIpAddress()));
            }
        });
        return nodes(balancer);
    }

    private List<String> nodes(String balancer) {
        return docker.listContainersCmd().withLabelFilter(Map.of(ElbV2VpcNetworkManager.BALANCER_LABEL, balancer)).exec()
                .stream().map(Container::getId).toList();
    }

    private ContainerNetwork onDocker(String container) {
        String network = config.docker().network().orElseThrow();
        return docker.inspectContainerCmd(container).exec().getNetworkSettings().getNetworks().values().stream()
                .filter(joined -> network.equals(joined.getNetworkID())).findFirst().orElseThrow();
    }

    private String interfaces(String node) {
        return ContainerExec.run(docker, node, new String[]{"cat", "/proc/net/if_inet6"}, 10).stdout().strip();
    }

    private String request(String client, String address) {
        ContainerExec.Result result = ContainerExec.run(docker, client, new String[]{"curl", "--globoff", "--silent",
                "--show-error", "--max-time", "3", "http://" + address + "/"}, 10);
        assertEquals(0, result.exitCode(), result.summary());
        return result.stdout().strip();
    }

    private String client() {
        String id = docker.createContainerCmd(config.network().securityGroupEnforcement().helperImage())
                .withHostConfig(HostConfig.newHostConfig().withNetworkMode(config.docker().network().orElseThrow()))
                .withEntrypoint("sleep").withCmd("300").withLabels(Map.of(
                        ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                .exec().getId();
        cleanup.addFirst(() -> docker.removeContainerCmd(id).withForce(true).exec());
        docker.startContainerCmd(id).exec();
        return id;
    }

    private String subnet(Ec2Client ec2, String vpc, int number, String block) {
        String id = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.94." + number + ".0/24")
                .ipv6CidrBlock(block.replace("00::/56", "0" + number + "::/64"))
                .availabilityZone("us-east-1" + (char) ('a' + number - 1))).subnet().subnetId();
        cleanup.addFirst(() -> ec2.deleteSubnet(r -> r.subnetId(id)));
        return id;
    }
}
