package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.BuildImageResultCallback;
import com.github.dockerjava.api.command.CreateNetworkCmd;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.FlociDockerHttpClient;
import io.floci.aws.services.ec2.net.VpcRoutingManager;
import io.floci.aws.services.elb.ElbClassicDnsRecordSource;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.DockerStop;
import io.floci.aws.testing.TestImages;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceStateName;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.NatGateway;
import software.amazon.awssdk.services.elasticloadbalancing.ElasticLoadBalancingClient;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.when;

@QuarkusTest
@TestProfile(Ec2PublicPeerPacketIntegrationTest.RoutedVpc.class)
@QuarkusTestResource(value = Ec2PublicPeerPacketIntegrationTest.ControlNetwork.class,
        restrictToAnnotatedClass = true)
public class Ec2PublicPeerPacketIntegrationTest {
    public static class RoutedVpc implements QuarkusTestProfile {
        private static final String NAMESPACE = "ec2-public-peers-" + UUID.randomUUID();

        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "floci.services.ec2.mock", "false",
                    "floci.services.ec2.vpc-networks.enabled", "true",
                    "floci.services.ec2.aws-faithful-private-ip", "true",
                    "floci.services.ec2.container-ips-routable", "true",
                    "floci.services.elb.mock", "false",
                    "floci.services.elb.vpc-frontends", "true",
                    "floci.network.security-group-enforcement.enabled", "true",
                    "floci.network.vpc-routing.enabled", "true",
                    "floci.network.vpc-routing.public-aws-api", "false",
                    "floci.docker.resource-namespace", NAMESPACE);
        }
    }

    @Inject EmulatorConfig config;
    @Inject Ec2Service service;
    @Inject VpcRoutingManager routing;
    @Inject ElbClassicDnsRecordSource balancers;
    @Inject DockerClient docker;
    @InjectMock AmiImageResolver images;
    @TestHTTPResource URI endpoint;
    @TempDir Path imageContext;
    final Deque<Executable> cleanup = new ArrayDeque<>();

    @BeforeEach
    void prepareOwnedNetworkAndGuestImage() throws Exception {
        assumeTrue(DockerAvailability.answers(docker), "Docker is required for public peer packets");
        Files.writeString(imageContext.resolve("Dockerfile"),
                "FROM " + TestImages.BUSYBOX + "\nRUN mkdir -p /var/lib\n"
                        + "LABEL floci.test.fixture=" + UUID.randomUUID() + "\n");
        try (BuildImageResultCallback build = docker.buildImageCmd(imageContext.toFile()).withPull(false).start()) {
            String image = build.awaitImageId(60, TimeUnit.SECONDS);
            cleanup.addFirst(() -> docker.removeImageCmd(image).exec());
            when(images.resolveImage("ami-public-peers")).thenReturn(ResolvedAmiImage.minimal(image));
        }
    }

    @AfterEach
    void deleteOwnedResources() {
        assertAll("Public peer packet resources", cleanup);
    }

    @Test
    void publicPeerPacketsRetainSourceIdentityAndRespectRoutesAndSecurityGroups() {
        Ec2Client sdk = Ec2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
        cleanup.addFirst(sdk::close);
        String vpc = sdk.createVpc(request -> request.cidrBlock("10.87.0.0/16")).vpc().vpcId();
        cleanup.addFirst(() -> deleteVpc(sdk, vpc));
        String firstSubnet = subnet(sdk, vpc, "10.87.1.0/24");
        String secondSubnet = subnet(sdk, vpc, "10.87.2.0/24");
        String gateway = sdk.createInternetGateway().internetGateway().internetGatewayId();
        cleanup.addFirst(() -> sdk.deleteInternetGateway(request -> request.internetGatewayId(gateway)));
        sdk.attachInternetGateway(request -> request.internetGatewayId(gateway).vpcId(vpc));
        cleanup.addFirst(() -> sdk.detachInternetGateway(request -> request.internetGatewayId(gateway).vpcId(vpc)));
        String table = sdk.describeRouteTables(request -> request.filters(
                filter -> filter.name("vpc-id").values(vpc),
                filter -> filter.name("association.main").values("true"))).routeTables().getFirst().routeTableId();
        sdk.createRoute(request -> request.routeTableId(table).destinationCidrBlock("0.0.0.0/0").gatewayId(gateway));
        cleanup.addFirst(() -> sdk.deleteRoute(request -> request.routeTableId(table)
                .destinationCidrBlock("0.0.0.0/0")));
        String group = sdk.createSecurityGroup(request -> request.vpcId(vpc)
                .groupName(config.docker().resourceNamespace().orElseThrow()).description("Public peer packet validation")).groupId();
        cleanup.addFirst(() -> sdk.deleteSecurityGroup(request -> request.groupId(group)));
        IpPermission ingress = IpPermission.builder().ipProtocol("tcp").fromPort(8080).toPort(8080)
                .userIdGroupPairs(pair -> pair.groupId(group)).build();
        sdk.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(ingress));
        String userData = Base64.getEncoder().encodeToString("""
                #!/bin/sh
                set -eu
                mkdir -p /www/cgi-bin
                cat > /www/cgi-bin/identity <<'CGI'
                #!/bin/sh
                printf 'Content-Type: text/plain\\r\\n\\r\\n%s' "$REMOTE_ADDR"
                CGI
                chmod 755 /www/cgi-bin/identity
                httpd -p 10.87.1.10:8080 -h /www
                """.getBytes(StandardCharsets.UTF_8));
        String target = launch(sdk, firstSubnet, group, "10.87.1.10", userData);
        String caller = launch(sdk, secondSubnet, group, "10.87.2.10", null);
        Instance targetIdentity = instance(sdk, target);
        assertNotEquals(targetIdentity.privateIpAddress(), targetIdentity.publicIpAddress());
        assertNotNull(targetIdentity.publicIpAddress());
        assertNotEquals("127.0.0.1", targetIdentity.publicIpAddress());
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertEquals(0, fetch(target, targetIdentity.privateIpAddress()).exitCode()));

        assertEquals("10.87.2.10", fetch(caller, targetIdentity.privateIpAddress()).stdout().strip());
        assertPublicSource(sdk, caller, targetIdentity.publicIpAddress());

        sdk.revokeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(ingress));
        assertDropped(caller, targetIdentity.publicIpAddress());
        sdk.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(ingress));
        assertPublicSource(sdk, caller, targetIdentity.publicIpAddress());

        sdk.detachInternetGateway(request -> request.internetGatewayId(gateway).vpcId(vpc));
        assertDropped(caller, targetIdentity.publicIpAddress());
        assertEquals("10.87.2.10", fetch(caller, targetIdentity.privateIpAddress()).stdout().strip());
        sdk.attachInternetGateway(request -> request.internetGatewayId(gateway).vpcId(vpc));
        assertPublicSource(sdk, caller, targetIdentity.publicIpAddress());

        sdk.stopInstances(request -> request.instanceIds(caller));
        await().atMost(Duration.ofSeconds(60)).until(() -> instance(sdk, caller).state().name()
                == InstanceStateName.STOPPED);
        sdk.startInstances(request -> request.instanceIds(caller));
        await().atMost(Duration.ofSeconds(60)).until(() -> instance(sdk, caller).state().name()
                == InstanceStateName.RUNNING);
        assertPublicSource(sdk, caller, targetIdentity.publicIpAddress());
    }

    String subnet(Ec2Client sdk, String vpc, String cidr) {
        String id = sdk.createSubnet(request -> request.vpcId(vpc).cidrBlock(cidr)).subnet().subnetId();
        cleanup.addFirst(() -> sdk.deleteSubnet(request -> request.subnetId(id)));
        return id;
    }

    @Test
    void externalCallerRequiresSecurityGroupAndInternetReturnRoute() {
        Ec2Client sdk = Ec2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
        cleanup.addFirst(sdk::close);
        String vpc = routedVpc(sdk, "10.90.0.0/16");
        String subnet = subnet(sdk, vpc, "10.90.1.0/24");
        String group = packetGroup(sdk, vpc, "external");
        String target = launch(sdk, subnet, group, "10.90.1.10",
                Base64.getEncoder().encodeToString("""
                        #!/bin/sh
                        set -eu
                        mkdir -p /www/cgi-bin
                        cat > /www/cgi-bin/identity <<'CGI'
                        #!/bin/sh
                        printf 'Content-Type: text/plain\\r\\n\\r\\n%s' "$REMOTE_ADDR"
                        CGI
                        chmod 755 /www/cgi-bin/identity
                        httpd -p 10.90.1.10:8080 -h /www
                        """.getBytes(StandardCharsets.UTF_8)));
        String address = instance(sdk, target).publicIpAddress();
        assertNotNull(address);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertEquals(0, fetch(target, "10.90.1.10").exitCode()));
        String caller = docker.createContainerCmd(TestImages.BUSYBOX)
                .withHostConfig(HostConfig.newHostConfig()
                        .withNetworkMode(config.docker().network().orElseThrow()))
                .withEntrypoint("sleep").withCmd("300").withLabels(Map.of(
                        ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                .exec().getId();
        cleanup.addFirst(() -> docker.removeContainerCmd(caller).withForce(true).exec());
        docker.startContainerCmd(caller).exec();
        String source = docker.inspectContainerCmd(caller).exec().getNetworkSettings().getNetworks()
                .values().iterator().next().getIpAddress();
        IpPermission ingress = addressPermission(source);
        assertNotEquals(0, externalFetch(caller, address).exitCode());
        sdk.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(ingress));
        ContainerExec.Result response = externalFetch(caller, address);
        assertEquals(0, response.exitCode(), response.summary());
        assertEquals(source, response.stdout().strip(), "The native server must see the external caller");

        String table = sdk.describeRouteTables(request -> request.filters(
                filter -> filter.name("vpc-id").values(vpc),
                filter -> filter.name("association.main").values("true"))).routeTables().getFirst().routeTableId();
        String gateway = sdk.describeRouteTables(request -> request.routeTableIds(table)).routeTables().getFirst()
                .routes().stream().filter(route -> "0.0.0.0/0".equals(route.destinationCidrBlock()))
                .findFirst().orElseThrow().gatewayId();
        sdk.deleteRoute(request -> request.routeTableId(table).destinationCidrBlock("0.0.0.0/0"));
        assertNotEquals(0, externalFetch(caller, address).exitCode());
        sdk.createRoute(request -> request.routeTableId(table).destinationCidrBlock("0.0.0.0/0").gatewayId(gateway));
        assertEquals(source, externalFetch(caller, address).stdout().strip());
        sdk.revokeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(ingress));
        assertNotEquals(0, externalFetch(caller, address).exitCode());
        sdk.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(ingress));
        assertEquals(source, externalFetch(caller, address).stdout().strip());
    }

    private ContainerExec.Result externalFetch(String caller, String address) {
        return ContainerExec.run(docker, caller,
                new String[]{"wget", "-T", "2", "-qO-", "http://" + address + ":8080/cgi-bin/identity"},
                5).throwIfTimedOut(caller);
    }

    @Test
    void privateCallerReachesPublicInstanceThroughNatWithTheAllocatedSource() {
        Ec2Client sdk = Ec2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
        cleanup.addFirst(sdk::close);
        String serverVpc = routedVpc(sdk, "10.88.0.0/16");
        String serverSubnet = subnet(sdk, serverVpc, "10.88.1.0/24");
        String serverGroup = packetGroup(sdk, serverVpc, "server");
        String target = launch(sdk, serverSubnet, serverGroup, "10.88.1.10",
                Base64.getEncoder().encodeToString("""
                        #!/bin/sh
                        set -eu
                        mkdir -p /www/cgi-bin
                        cat > /www/cgi-bin/identity <<'CGI'
                        #!/bin/sh
                        printf 'Content-Type: text/plain\\r\\n\\r\\n%s' "$REMOTE_ADDR"
                        CGI
                        chmod 755 /www/cgi-bin/identity
                        httpd -p 10.88.1.10:8080 -h /www
                        """.getBytes(StandardCharsets.UTF_8)));
        String destination = instance(sdk, target).publicIpAddress();
        assertNotNull(destination);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertEquals(0, fetch(target, "10.88.1.10").exitCode()));

        String callerVpc = routedVpc(sdk, "10.89.0.0/16");
        String privateSubnet = subnet(sdk, callerVpc, "10.89.2.0/24");
        NatGateway nat = natGatewayFor(sdk, callerVpc, subnet(sdk, callerVpc, "10.89.1.0/24"), privateSubnet);
        String publicSource = nat.natGatewayAddresses().getFirst().publicIp();
        String table = sdk.describeRouteTables(request -> request.filters(filter -> filter.name("association.subnet-id")
                .values(privateSubnet))).routeTables().getFirst().routeTableId();
        String caller = launch(sdk, privateSubnet, packetGroup(sdk, callerVpc, "caller"),
                "10.89.2.10", null, false);
        assertNull(instance(sdk, caller).publicIpAddress(), "The caller must use its subnet NAT route");
        IpPermission privateSource = addressPermission("10.89.2.10");
        sdk.authorizeSecurityGroupIngress(request -> request.groupId(serverGroup).ipPermissions(privateSource));
        assertDropped(caller, destination);
        IpPermission natSource = addressPermission(publicSource);
        sdk.authorizeSecurityGroupIngress(request -> request.groupId(serverGroup).ipPermissions(natSource));
        ContainerExec.Result response = fetch(caller, destination);
        assertEquals(0, response.exitCode(), response.summary());
        assertEquals(publicSource, response.stdout().strip(), "The server must see the NAT allocation");
        assertDropped(caller, "10.88.1.10");

        sdk.deleteRoute(request -> request.routeTableId(table).destinationCidrBlock("0.0.0.0/0"));
        assertDropped(caller, destination);
        sdk.createRoute(request -> request.routeTableId(table).destinationCidrBlock("0.0.0.0/0")
                .natGatewayId(nat.natGatewayId()));
        assertEquals(publicSource, fetch(caller, destination).stdout().strip());
        sdk.revokeSecurityGroupIngress(request -> request.groupId(serverGroup).ipPermissions(natSource));
        assertDropped(caller, destination);
    }

    // Catches: an instance with a public address reached its public peers but no load balancer's public address.
    @Test
    void publicInstanceReachesALoadBalancerThroughItsInternetGatewayFromItsPublicAddress() {
        Ec2Client sdk = Ec2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
        cleanup.addFirst(sdk::close);
        ElasticLoadBalancingClient elb = ElasticLoadBalancingClient.builder().endpointOverride(endpoint)
                .region(Region.US_EAST_1).httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
        cleanup.addFirst(elb::close);
        String serverVpc = routedVpc(sdk, "10.92.0.0/16");
        String serverSubnet = subnet(sdk, serverVpc, "10.92.1.0/24");
        String frontendGroup = packetGroup(sdk, serverVpc, "frontend");
        String backendGroup = packetGroup(sdk, serverVpc, "backend");
        sdk.authorizeSecurityGroupIngress(request -> request.groupId(backendGroup).ipPermissions(
                IpPermission.builder().ipProtocol("tcp").fromPort(8080).toPort(8080)
                        .userIdGroupPairs(pair -> pair.groupId(frontendGroup)).build()));
        String backend = launch(sdk, serverSubnet, backendGroup, "10.92.1.10",
                Base64.getEncoder().encodeToString("""
                        #!/bin/sh
                        set -eu
                        mkdir -p /www/cgi-bin
                        cat > /www/cgi-bin/identity <<'CGI'
                        #!/bin/sh
                        printf 'Content-Type: text/plain\\r\\n\\r\\n%s' "$HTTP_X_FORWARDED_FOR"
                        CGI
                        chmod 755 /www/cgi-bin/identity
                        httpd -p 10.92.1.10:8080 -h /www
                        """.getBytes(StandardCharsets.UTF_8)));
        String name = "public-peers";
        String hostname = elb.createLoadBalancer(request -> request.loadBalancerName(name).scheme("internet-facing")
                .subnets(serverSubnet).securityGroups(frontendGroup).listeners(listener -> listener.protocol("HTTP")
                        .loadBalancerPort(8080).instanceProtocol("HTTP").instancePort(8080))).dnsName();
        cleanup.addFirst(() -> elb.deleteLoadBalancer(request -> request.loadBalancerName(name)));
        elb.configureHealthCheck(request -> request.loadBalancerName(name).healthCheck(check -> check
                .target("TCP:8080").interval(5).timeout(2).healthyThreshold(2).unhealthyThreshold(2)));
        elb.registerInstancesWithLoadBalancer(request -> request.loadBalancerName(name)
                .instances(instance -> instance.instanceId(backend)));
        await().atMost(Duration.ofSeconds(60)).until(() -> "InService".equals(elb.describeInstanceHealth(request ->
                request.loadBalancerName(name)).instanceStates().getFirst().state()));
        String destination = balancers.resolveIpv4(hostname).orElseThrow().addresses().getFirst();

        String callerVpc = routedVpc(sdk, "10.93.0.0/16");
        String caller = launch(sdk, subnet(sdk, callerVpc, "10.93.1.0/24"), packetGroup(sdk, callerVpc, "client"),
                "10.93.1.10", null);
        assertDropped(caller, destination);
        // It does not come from its address in its own VPC.
        sdk.authorizeSecurityGroupIngress(request -> request.groupId(frontendGroup).ipPermissions(
                IpPermission.builder().ipProtocol("tcp").fromPort(8080).toPort(8080)
                        .ipRanges(range -> range.cidrIp("10.93.0.0/16")).build()));
        assertDropped(caller, destination);
        IpPermission permission = addressPermission(instance(sdk, caller).publicIpAddress());
        sdk.authorizeSecurityGroupIngress(request -> request.groupId(frontendGroup).ipPermissions(permission));
        assertPublicSource(sdk, caller, destination);

        String table = sdk.describeRouteTables(request -> request.filters(
                filter -> filter.name("vpc-id").values(callerVpc),
                filter -> filter.name("association.main").values("true"))).routeTables().getFirst().routeTableId();
        sdk.deleteRoute(request -> request.routeTableId(table).destinationCidrBlock("0.0.0.0/0"));
        assertDropped(caller, destination);
        String gateway = sdk.describeInternetGateways(request -> request.filters(
                filter -> filter.name("attachment.vpc-id").values(callerVpc))).internetGateways().getFirst()
                .internetGatewayId();
        sdk.createRoute(request -> request.routeTableId(table).destinationCidrBlock("0.0.0.0/0").gatewayId(gateway));
        assertPublicSource(sdk, caller, destination);
        sdk.revokeSecurityGroupIngress(request -> request.groupId(frontendGroup).ipPermissions(permission));
        assertDropped(caller, destination);
    }

    @Test
    void stoppedNamespaceWithdrawsItsPublicRouteWithoutQuarantiningSurvivors() {
        Ec2Client sdk = Ec2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
        cleanup.addFirst(sdk::close);
        String vpc = routedVpc(sdk, "10.91.0.0/16");
        String subnet = subnet(sdk, vpc, "10.91.1.0/24");
        String group = packetGroup(sdk, vpc, "retirement");
        sdk.authorizeSecurityGroupIngress(request -> request.groupId(group).ipPermissions(
                IpPermission.builder().ipProtocol("tcp").fromPort(8080).toPort(8080)
                        .userIdGroupPairs(pair -> pair.groupId(group)).build()));
        String target = launch(sdk, subnet, group, "10.91.1.10",
                Base64.getEncoder().encodeToString("""
                        #!/bin/sh
                        set -eu
                        mkdir -p /www/cgi-bin
                        cat > /www/cgi-bin/identity <<'CGI'
                        #!/bin/sh
                        printf 'Content-Type: text/plain\\r\\n\\r\\n%s' "$REMOTE_ADDR"
                        CGI
                        chmod 755 /www/cgi-bin/identity
                        httpd -p 10.91.1.10:8080 -h /www
                        """.getBytes(StandardCharsets.UTF_8)));
        String retiring = launch(sdk, subnet, group, "10.91.1.11", null);
        String survivor = launch(sdk, subnet, group, "10.91.1.12", null);
        String destination = instance(sdk, target).publicIpAddress();
        String retiringAddress = instance(sdk, retiring).publicIpAddress();
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertEquals(0, fetch(target, "10.91.1.10").exitCode()));
        assertPublicSource(sdk, survivor, destination);
        assertTrue(routing.publicInstanceAddresses().contains(retiringAddress));

        String guest = service.describeInstances("us-east-1", List.of(retiring), Map.of())
                .getFirst().getInstances().getFirst().getDockerContainerId();
        String networkMode = docker.inspectContainerCmd(guest).exec().getHostConfig().getNetworkMode();
        assertTrue(networkMode.startsWith("container:"), "The guest must use its protected namespace");
        String namespace = networkMode.substring("container:".length());
        DockerStop.stopAndAwaitListed(docker, namespace);

        assertDoesNotThrow(routing::reconcile);

        assertFalse(routing.publicInstanceAddresses().contains(retiringAddress));
        assertPublicSource(sdk, survivor, destination);
        assertFalse(docker.inspectContainerCmd(namespace).exec().getState().getRunning(),
                "Routing must leave restarting the stopped namespace to its owner");
    }

    String routedVpc(Ec2Client sdk, String cidr) {
        String vpc = sdk.createVpc(request -> request.cidrBlock(cidr)).vpc().vpcId();
        cleanup.addFirst(() -> deleteVpc(sdk, vpc));
        String gateway = sdk.createInternetGateway().internetGateway().internetGatewayId();
        cleanup.addFirst(() -> sdk.deleteInternetGateway(request -> request.internetGatewayId(gateway)));
        sdk.attachInternetGateway(request -> request.vpcId(vpc).internetGatewayId(gateway));
        cleanup.addFirst(() -> sdk.detachInternetGateway(request -> request.vpcId(vpc).internetGatewayId(gateway)));
        String table = sdk.describeRouteTables(request -> request.filters(
                filter -> filter.name("vpc-id").values(vpc),
                filter -> filter.name("association.main").values("true"))).routeTables().getFirst().routeTableId();
        sdk.createRoute(request -> request.routeTableId(table).destinationCidrBlock("0.0.0.0/0").gatewayId(gateway));
        return vpc;
    }

    /** A gateway in {@code publicSubnet} that is the way out of {@code privateSubnet}. */
    NatGateway natGatewayFor(Ec2Client sdk, String vpc, String publicSubnet, String privateSubnet) {
        String allocation = sdk.allocateAddress(request -> request.domain("vpc")).allocationId();
        cleanup.addFirst(() -> sdk.releaseAddress(request -> request.allocationId(allocation)));
        NatGateway nat = sdk.createNatGateway(request -> request.subnetId(publicSubnet)
                .allocationId(allocation)).natGateway();
        cleanup.addFirst(() -> sdk.deleteNatGateway(request -> request.natGatewayId(nat.natGatewayId())));
        assertEquals("available", nat.stateAsString());
        String table = sdk.createRouteTable(request -> request.vpcId(vpc)).routeTable().routeTableId();
        cleanup.addFirst(() -> sdk.deleteRouteTable(request -> request.routeTableId(table)));
        String association = sdk.associateRouteTable(request -> request.routeTableId(table)
                .subnetId(privateSubnet)).associationId();
        cleanup.addFirst(() -> sdk.disassociateRouteTable(request -> request.associationId(association)));
        sdk.createRoute(request -> request.routeTableId(table).destinationCidrBlock("0.0.0.0/0")
                .natGatewayId(nat.natGatewayId()));
        return nat;
    }

    private void deleteVpc(Ec2Client sdk, String vpc) {
        sdk.deleteVpc(request -> request.vpcId(vpc));
        await("Packet VPC network removal").atMost(Duration.ofSeconds(30)).until(() ->
                docker.listNetworksCmd().withFilter("label", List.of(
                        ContainerStorageHelper.OWNER_LABEL + "=" + ContainerStorageHelper.ownerIdentity(config),
                        ContainerStorageHelper.RESOURCE_ID_LABEL + "=" + vpc)).exec().isEmpty());
    }

    String packetGroup(Ec2Client sdk, String vpc, String name) {
        String group = sdk.createSecurityGroup(request -> request.vpcId(vpc)
                .groupName("nat-peer-" + name).description("NAT peer packet validation")).groupId();
        cleanup.addFirst(() -> sdk.deleteSecurityGroup(request -> request.groupId(group)));
        return group;
    }

    private static IpPermission addressPermission(String address) {
        return IpPermission.builder().ipProtocol("tcp").fromPort(8080).toPort(8080)
                .ipRanges(range -> range.cidrIp(address + "/32")).build();
    }

    private String launch(Ec2Client sdk, String subnet, String group, String address, String userData) {
        return launch(sdk, subnet, group, address, userData, true);
    }

    String launch(Ec2Client sdk, String subnet, String group, String address, String userData,
                  boolean publicAddress) {
        String id = sdk.runInstances(request -> request.imageId("ami-public-peers").instanceType("t3.micro")
                .networkInterfaces(eni -> eni.deviceIndex(0).subnetId(subnet).groups(group)
                        .privateIpAddress(address).associatePublicIpAddress(publicAddress))
                .userData(userData).minCount(1).maxCount(1)).instances().getFirst().instanceId();
        cleanup.addFirst(() -> {
            sdk.terminateInstances(request -> request.instanceIds(id));
            await().atMost(Duration.ofSeconds(60)).until(() -> instance(sdk, id).state().name()
                    == InstanceStateName.TERMINATED);
        });
        await().atMost(Duration.ofSeconds(60)).until(() -> instance(sdk, id).state().name()
                == InstanceStateName.RUNNING);
        return id;
    }

    private static Instance instance(Ec2Client sdk, String id) {
        return sdk.describeInstances(request -> request.instanceIds(id)).reservations()
                .getFirst().instances().getFirst();
    }

    private void assertPublicSource(Ec2Client sdk, String caller, String destination) {
        ContainerExec.Result response = fetch(caller, destination);
        assertEquals(0, response.exitCode(), response.summary());
        assertEquals(instance(sdk, caller).publicIpAddress(), response.stdout().strip());
    }

    private void assertDropped(String caller, String destination) {
        long started = System.nanoTime();
        assertNotEquals(0, fetch(caller, destination).exitCode());
        assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() >= 1500);
    }

    private ContainerExec.Result fetch(String instance, String address) {
        String guest = service.describeInstances("us-east-1", List.of(instance), Map.of())
                .getFirst().getInstances().getFirst().getDockerContainerId();
        ContainerExec.Result result = ContainerExec.run(docker, guest,
                new String[]{"wget", "-q", "-T", "2", "-O", "-", "http://" + address + ":8080/cgi-bin/identity"}, 10);
        assertFalse(result.timedOut(), result.summary());
        return result;
    }

    public static class ControlNetwork implements QuarkusTestResourceLifecycleManager {
        private DockerClient docker;
        private String network;
        private String runner;

        @Override
        public Map<String, String> start() {
            DefaultDockerClientConfig config = DefaultDockerClientConfig.createDefaultConfigBuilder().build();
            docker = DockerClientImpl.getInstance(config, new FlociDockerHttpClient.Builder()
                    .dockerHost(config.getDockerHost()).sslConfig(config.getSSLConfig())
                    .connectionTimeout(Duration.ofSeconds(10)).responseTimeout(Duration.ofSeconds(30)).build());
            if (!DockerAvailability.answers(docker)) {
                stop();
                return Map.of();
            }
            try {
                network = network(docker.createNetworkCmd().withName("floci-public-peer-control-" + UUID.randomUUID())
                        .withInternal(true)).exec().getId();
                String address = docker.inspectNetworkCmd().withNetworkId(network).exec()
                        .getIpam().getConfig().stream().map(Network.Ipam.Config::getGateway)
                        .filter(gateway -> gateway != null && !gateway.contains(":")).findFirst().orElseThrow();
                CurrentContainerNetworkResolver self = new CurrentContainerNetworkResolver(docker,
                        new ContainerDetector());
                runner = self.resolveContainerId().orElse(null);
                String primaryDns = self.resolveContainerIp().orElse(address);
                if (runner != null) {
                    docker.connectToNetworkCmd().withContainerId(runner).withNetworkId(network).exec();
                    String networkName = docker.inspectNetworkCmd().withNetworkId(network).exec().getName();
                    address = docker.inspectContainerCmd(runner).exec().getNetworkSettings()
                            .getNetworks().get(networkName).getIpAddress();
                }
                return Map.of("floci.docker.network", network,
                        "floci.docker.host-override", address,
                        "floci.dns.listen-address", primaryDns);
            } catch (RuntimeException failure) {
                try {
                    stop();
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
        }

        protected CreateNetworkCmd network(CreateNetworkCmd create) {
            return create;
        }

        @Override
        public void stop() {
            try {
                if (network != null) {
                    if (runner != null) {
                        docker.disconnectFromNetworkCmd().withContainerId(runner).withNetworkId(network).exec();
                        runner = null;
                    }
                    docker.removeNetworkCmd(network).exec();
                    network = null;
                }
            } finally {
                if (docker != null) {
                    try {
                        docker.close();
                    } catch (IOException failure) {
                        throw new IllegalStateException("Cannot close the public-peer network Docker client", failure);
                    }
                }
            }
        }
    }
}
