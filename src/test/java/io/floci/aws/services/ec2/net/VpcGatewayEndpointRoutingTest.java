package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.ListedContainers;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceListResult;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Gateway endpoints admit S3 and DynamoDB from a subnet whose effective route table they list, and nothing else. */
class VpcGatewayEndpointRoutingTest {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String HELPER = "lambda-helper";
    private static final String LOGICAL = "10.0.2.10";
    private static final String TRANSPORT = "172.18.0.2";
    private static final String BACKEND = "172.18.0.1";
    private static final String INTERFACES = "{ 10.0.1.21, 10.0.3.21 }";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final VpcNetworkManager vpcs = mock(VpcNetworkManager.class);
    private final DockerClient docker = ListedContainers.of(mock(DockerClient.class, RETURNS_DEEP_STUBS));
    private final ContainerReachableEndpoint reachable = mock(ContainerReachableEndpoint.class);
    private final VpcRoutingManager manager = new VpcRoutingManager(config, ec2, vpcs, docker,
            mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class), JSON, reachable);
    private final List<String> scripts = new ArrayList<>();
    private final Map<String, Network.ContainerNetworkConfig> transportMembers = new HashMap<>();
    private RouteTable isolated;
    private RouteTable other;
    private VpcEndpoint s3;

    @BeforeEach
    void isolatedSubnetWithAnS3GatewayEndpoint() {
        when(config.network().vpcRouting().enabled()).thenReturn(true);
        when(config.network().vpcRouting().publicAwsApi()).thenReturn(true);
        when(config.network().vpcRouting().publicAwsApiUpstreamHost()).thenReturn(Optional.empty());
        when(config.network().vpcRouting().publicAwsApiNativeHttps()).thenReturn(false);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.services().ec2().awsFaithfulPrivateIp()).thenReturn(true);
        when(vpcs.enabled()).thenReturn(true);
        when(vpcs.effectiveVpcCidr(ACCOUNT, REGION, "vpc")).thenReturn(Optional.of("10.0.0.0/16"));
        when(reachable.baseUrl(false)).thenReturn("http://" + BACKEND + ":4566");
        when(reachable.port()).thenReturn(4566);

        isolated = table("rtb-isolated", "subnet");
        other = table("rtb-other", null);
        RouteTableAssociation main = new RouteTableAssociation();
        main.setMain(true);
        main.setAssociationState("associated");
        other.getAssociations().add(main);
        when(ec2.describeRouteTables(REGION, List.of(), Map.of())).thenReturn(List.of(isolated, other));
        when(ec2.natGatewaysAsStored(REGION)).thenReturn(List.of());
        when(ec2.describeInternetGateways(REGION, List.of(), Map.of())).thenReturn(List.of());
        s3 = gatewayEndpoint("com.amazonaws." + REGION + ".s3", "rtb-isolated");
        when(ec2.describeVpcEndpoints(REGION, List.of(), Map.of())).thenReturn(List.of(s3));

        NetworkInterface eni = new NetworkInterface();
        eni.setNetworkInterfaceId("eni-lambda");
        eni.setVpcId("vpc");
        eni.setSubnetId("subnet");
        eni.setPrivateIpAddress(LOGICAL);
        when(ec2.describeNetworkInterfaces(ACCOUNT, REGION, List.of("eni-lambda"), Map.of()))
                .thenReturn(new NetworkInterfaceListResult(List.of(eni), null));
        when(docker.inspectContainerCmd(HELPER).exec().getNetworkSettings().getNetworks()).thenReturn(Map.of(
                "control", attachment("control-network", TRANSPORT), "vpc", attachment("vpc-network", LOGICAL)));
        when(docker.inspectContainerCmd(HELPER).exec().getState().getRunning()).thenReturn(true);
        transportMembers.put("floci", JSON.convertValue(Map.of("IPv4Address", BACKEND + "/16"),
                Network.ContainerNetworkConfig.class));
        Network control = mock(Network.class);
        when(control.getContainers()).thenReturn(transportMembers);
        when(docker.inspectNetworkCmd().withNetworkId("control-network").exec()).thenReturn(control);
        when(docker.inspectNetworkCmd().withNetworkId("other-network").exec()).thenReturn(control);
        ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
        ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
        when(created.getId()).thenReturn("helper-exec");
        when(create.exec()).thenReturn(created);
        when(docker.execCreateCmd(HELPER)).thenReturn(create);
        doAnswer(invocation -> {
            String[] argv = (String[]) invocation.getRawArguments()[0];
            if (argv.length == 3 && "sh".equals(argv[0])) {
                scripts.add(argv[2]);
            }
            return create;
        }).when(create).withCmd(any(String[].class));
        when(docker.inspectExecCmd("helper-exec").exec().getExitCodeLong()).thenReturn(0L);
        when(docker.execStartCmd("helper-exec").exec(any())).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            String addresses = JSON.writeValueAsString(List.of(
                    Map.of("ifname", "eth0", "addr_info", List.of(Map.of("local", TRANSPORT))),
                    Map.of("ifname", "eth1", "addr_info", List.of(Map.of("local", LOGICAL)))));
            callback.onNext(new Frame(StreamType.STDOUT, addresses.getBytes(StandardCharsets.UTF_8)));
            callback.onComplete();
            return callback;
        });
    }

    @Test
    void anAvailableS3EndpointOnTheSubnetsTableAdmitsOnlyS3ToTheApiBackend() {
        register();

        String installed = latest();
        assertTrue(installed.contains("\n192.0.2.3 dev eth0 scope link src " + LOGICAL + "\n"));
        for (int port : List.of(80, 443)) {
            assertTrue(installed.contains("add rule ip floci_gateway_api destination ip daddr 192.0.2.3 tcp dport "
                    + port + " dnat to " + BACKEND + ":4566"));
            assertTrue(installed.contains("insert rule inet floci_vpc_routes egress meta l4proto tcp ct direction"
                    + " original ct status dnat ct original ip daddr 192.0.2.3 ct original proto-dst " + port
                    + " ip daddr " + BACKEND + " tcp dport 4566 counter accept"));
            assertTrue(installed.contains("add rule ip floci_gateway_api source oifname \"eth0\" ip saddr " + LOGICAL
                    + " ip daddr " + BACKEND + " tcp dport 4566 ct original ip daddr 192.0.2.3 ct original"
                    + " proto-dst " + port + " snat to " + TRANSPORT));
        }
        assertFalse(installed.contains("egress ip daddr 192.0.2.3 counter drop"));
        assertTrue(installed.contains("egress ip daddr 192.0.2.4 counter drop"),
                "An S3 endpoint must not admit DynamoDB");
        assertTrue(installed.contains("egress ip daddr 192.0.2.1 counter drop"),
                "An S3 endpoint must not open the rest of the public API");
        assertFalse(installed.contains("daddr 192.0.2.4 tcp dport"));
        assertEquals(Set.of("s3"), manager.gatewayEndpointServices(ACCOUNT, REGION, "vpc", "eni-lambda"));
    }

    /** The namespaces of a fleet share one transport network, whose description lists every container on it. */
    @Test
    void aPassReadsTheSharedNetworkAndTopologyOnceHoweverManyNamespacesItPlans() {
        register();
        for (int index = 2; index <= 4; index++) {
            registerPeer(index, "control-network");
        }
        clearInvocations(docker, ec2);

        manager.reconcile();

        verify(docker, times(1)).inspectNetworkCmd();
        verify(docker, never()).inspectContainerCmd(anyString());
        verify(docker, never()).execCreateCmd(anyString());
        verify(ec2, times(1)).describeRouteTables(REGION, List.of(), Map.of());
        verify(ec2, times(1)).describeVpcEndpoints(REGION, List.of(), Map.of());

        // The next pass reads them again: a backend that left the transport network is withdrawn from every namespace.
        transportMembers.clear();
        scripts.clear();
        manager.reconcile();
        assertEquals(4, scripts.size());
        scripts.forEach(this::assertRevoked);
    }

    /** Without its transport network a namespace only loses the endpoint; the pass goes on for the others. */
    @Test
    void aVanishedTransportNetworkUnroutesTheEndpointOfItsOwnNamespaceOnly() {
        register();
        registerPeer(2, "other-network");
        when(docker.inspectContainerCmd(HELPER + 2).exec().getState().getRunning()).thenReturn(true);
        when(docker.inspectContainerCmd(HELPER).exec().getNetworkSettings().getNetworks())
                .thenReturn(Map.of("vpc", attachment("vpc-network", LOGICAL)));
        when(docker.inspectNetworkCmd().withNetworkId("control-network").exec())
                .thenThrow(new NotFoundException("network control-network not found"));
        scripts.clear();

        manager.reconcile();

        assertEquals(1, scripts.size(), "the other namespace keeps its policy");
        assertRevoked(latest());

        // Its helper is on another network now: the next pass finds it there.
        when(docker.inspectContainerCmd(HELPER).exec().getNetworkSettings().getNetworks()).thenReturn(Map.of(
                "control", attachment("other-network", TRANSPORT), "vpc", attachment("vpc-network", LOGICAL)));
        manager.reconcile();
        assertTrue(latest().contains("dnat to " + BACKEND + ":4566"));
    }

    @Test
    void deletingTheEndpointRevokesItOnTheNextReconciliation() {
        register();
        when(ec2.describeVpcEndpoints(REGION, List.of(), Map.of())).thenReturn(List.of());

        manager.reconcile();

        assertRevoked(latest());
        assertEquals(Set.of(), manager.gatewayEndpointServices(ACCOUNT, REGION, "vpc", "eni-lambda"));
    }

    @Test
    void removingTheRouteTableFromTheEndpointRevokesIt() {
        register();
        s3.setRouteTableIds(new ArrayList<>(List.of("rtb-other-vpc")));

        manager.reconcile();

        assertRevoked(latest());
    }

    @Test
    void reassociatingTheSubnetToAnUnlistedTableRevokesIt() {
        register();
        isolated.getAssociations().getFirst().setAssociationState("disassociated");

        manager.reconcile();

        assertRevoked(latest());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Gateway", "Interface"})
    void aRouteThatLeadsNobodyKnowsWhereRevokesTheEndpointOfItsOwnSubnetAlone(String type) {
        if ("Interface".equals(type)) {
            when(ec2.describeVpcEndpoints(REGION, List.of(), Map.of())).thenReturn(List.of(inspectorScan()));
        }
        register();
        assertTrue(latest().contains("dnat to " + BACKEND + ":4566"));
        Route lost = new Route();
        lost.setDestinationPrefixListId("pl-gone");
        isolated.setRoutes(new ArrayList<>(List.of(lost)));

        manager.reconcile();

        assertFalse(latest().contains("dnat to "), latest());
        isolated.setRoutes(new ArrayList<>());
        other.setRoutes(new ArrayList<>(List.of(lost)));
        manager.reconcile();
        assertTrue(latest().contains("dnat to " + BACKEND + ":4566"));
    }

    @Test
    void theMainTableServesASubnetWithoutAnExplicitAssociation() {
        isolated.getAssociations().clear();
        s3.setRouteTableIds(new ArrayList<>(List.of("rtb-other")));

        register();

        assertTrue(latest().contains("dnat to " + BACKEND + ":4566"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"region", "vpc", "pending", "deleted", "interface", "dynamodb"})
    void otherRegionsVpcsStatesTypesAndServicesDoNotAdmitS3(String variant) {
        switch (variant) {
            case "region" -> s3.setServiceName("com.amazonaws.us-west-2.s3");
            case "vpc" -> s3.setVpcId("vpc-other");
            case "pending", "deleted" -> s3.setState(variant);
            case "interface" -> s3.setVpcEndpointType("Interface");
            default -> s3.setServiceName("com.amazonaws." + REGION + ".dynamodb");
        }

        register();

        String installed = latest();
        assertTrue(installed.contains("egress ip daddr 192.0.2.3 counter drop"));
        assertFalse(installed.contains("floci_gateway_api destination ip daddr 192.0.2.3"));
        boolean dynamoDb = "dynamodb".equals(variant);
        assertEquals(!dynamoDb, installed.contains("egress ip daddr 192.0.2.4 counter drop"));
        assertEquals(dynamoDb, installed.contains("ip daddr 192.0.2.4 tcp dport 443 dnat to " + BACKEND + ":4566"));
    }

    @Test
    void aBackendOffTheCallersTransportBridgeFailsClosed() {
        transportMembers.clear();

        register();

        assertTrue(latest().contains("egress ip daddr 192.0.2.3 counter drop"));
        assertFalse(latest().contains("floci_gateway_api"));
    }

    @Test
    void routingWithoutThePublicApiLeavesThePolicyUnchanged() {
        when(config.network().vpcRouting().publicAwsApi()).thenReturn(false);

        register();

        assertFalse(latest().contains("192.0.2.3"));
        assertFalse(latest().contains("floci_gateway_api"));
        assertEquals(Set.of(), manager.gatewayEndpointServices(ACCOUNT, REGION, "vpc", "eni-lambda"));
    }

    @Test
    void anUpstreamFrontDoorOnTheTransportBridgeReceivesBothPorts() {
        when(config.network().vpcRouting().publicAwsApiUpstreamHost()).thenReturn(Optional.of("172.18.0.20"));
        when(config.network().vpcRouting().publicAwsApiUpstreamHttpPort()).thenReturn(80);
        when(config.network().vpcRouting().publicAwsApiUpstreamHttpsPort()).thenReturn(443);
        transportMembers.put("frontdoor", JSON.convertValue(Map.of("IPv4Address", "172.18.0.20/16"),
                Network.ContainerNetworkConfig.class));

        register();

        assertTrue(latest().contains("ip daddr 192.0.2.3 tcp dport 80 dnat to 172.18.0.20:80"));
        assertTrue(latest().contains("ip daddr 192.0.2.3 tcp dport 443 dnat to 172.18.0.20:443"));
    }

    @Test
    void securityGroupsJudgeTranslatedGatewayTrafficByItsOriginalDestination() {
        SecurityGroup open = new SecurityGroup();
        open.getIpPermissionsEgress().add(egress("0.0.0.0/0"));
        SecurityGroup local = new SecurityGroup();
        local.getIpPermissionsEgress().add(egress("10.0.0.0/16"));
        String original = "ct status dnat ct original ip daddr 192.0.2.3 ct original proto-dst 443";

        assertTrue(compile(open).contains(original + " counter accept"));
        assertTrue(compile(local).contains(original + " counter drop"));
        assertTrue(compile(local).contains("ct original ip daddr 192.0.2.4 ct original proto-dst 80 counter drop"));
    }

    @Test
    void anInterfaceEndpointWithPrivateDnsAdmitsItsInterfacesToEverySubnetOfItsVpc() {
        when(ec2.describeVpcEndpoints(REGION, List.of(), Map.of())).thenReturn(List.of(inspectorScan()));

        register();

        String installed = latest();
        for (String address : List.of("10.0.1.21", "10.0.3.21")) {
            assertTrue(installed.contains("\n" + address + " dev eth0 scope link src " + LOGICAL + "\n"), installed);
        }
        for (int port : List.of(80, 443)) {
            assertTrue(installed.contains("add rule ip floci_gateway_api destination ip daddr " + INTERFACES
                    + " tcp dport " + port + " dnat to " + BACKEND + ":4566"));
            assertTrue(installed.contains("insert rule inet floci_vpc_routes egress meta l4proto tcp ct direction"
                    + " original ct status dnat ct original ip daddr " + INTERFACES + " ct original proto-dst " + port
                    + " ip daddr " + BACKEND + " tcp dport 4566 counter accept"));
        }
        assertTrue(installed.contains("ct original ip daddr { 10.0.1.21, 10.0.3.21, 192.0.2.3, 192.0.2.4 }"
                + " counter drop"));
        assertTrue(installed.contains("egress ip daddr 192.0.2.1 counter drop"),
                "An interface endpoint must not open the rest of the public API");
        assertTrue(installed.contains("egress ip daddr 192.0.2.3 counter drop"));
        assertEquals(Map.of("inspector-scan.us-east-1.amazonaws.com", List.of("10.0.1.21", "10.0.3.21")),
                manager.interfaceEndpoints(ACCOUNT, REGION, "vpc"));
        assertEquals(Map.of(), manager.interfaceEndpoints(ACCOUNT, REGION, "vpc-other"));
    }

    @Test
    void disablingPrivateDnsOrDeletingTheInterfaceEndpointRevokesItOnTheNextReconciliation() {
        VpcEndpoint endpoint = inspectorScan();
        when(ec2.describeVpcEndpoints(REGION, List.of(), Map.of())).thenReturn(List.of(endpoint));
        register();
        assertTrue(latest().contains("ip daddr " + INTERFACES + " tcp dport 443 dnat to " + BACKEND + ":4566"));

        endpoint.setPrivateDnsEnabled(false);
        manager.reconcile();
        assertInterfaceRevoked(latest());
        assertEquals(Map.of(), manager.interfaceEndpoints(ACCOUNT, REGION, "vpc"));

        endpoint.setPrivateDnsEnabled(true);
        manager.reconcile();
        assertTrue(latest().contains("ip daddr " + INTERFACES + " tcp dport 443 dnat to " + BACKEND + ":4566"));

        when(ec2.describeVpcEndpoints(REGION, List.of(), Map.of())).thenReturn(List.of());
        manager.reconcile();
        assertInterfaceRevoked(latest());
    }

    @ParameterizedTest
    @ValueSource(strings = {"disabled", "pending", "deleted", "vpc", "gateway", "endpoint-service", "region"})
    void otherInterfaceEndpointsDoNotAdmitTheirInterfaces(String variant) {
        VpcEndpoint endpoint = inspectorScan();
        switch (variant) {
            case "disabled" -> endpoint.setPrivateDnsEnabled(false);
            case "pending" -> endpoint.setState("pendingAcceptance");
            case "deleted" -> endpoint.setState("deleted");
            case "vpc" -> endpoint.setVpcId("vpc-other");
            case "gateway" -> endpoint.setVpcEndpointType("Gateway");
            case "endpoint-service" -> endpoint.setServiceName("com.amazonaws.vpce." + REGION
                    + ".vpce-svc-0123456789abcdef0");
            default -> endpoint.setServiceName("com.amazonaws.us-west-2.inspector-scan");
        }
        when(ec2.describeVpcEndpoints(REGION, List.of(), Map.of())).thenReturn(List.of(endpoint));

        register();

        assertInterfaceRevoked(latest());
        assertEquals(Map.of(), manager.interfaceEndpoints(ACCOUNT, REGION, "vpc"));
    }

    @Test
    void interfaceEndpointsAreFoundByTheirPrivateDnsNames() {
        VpcEndpoint ecr = inspectorScan();
        ecr.setServiceName("com.amazonaws." + REGION + ".ecr.dkr");
        VpcEndpoint logs = inspectorScan();
        logs.setServiceName("com.amazonaws." + REGION + ".logs");
        VpcEndpoint dynamodb = inspectorScan();
        dynamodb.setServiceName("com.amazonaws." + REGION + ".dynamodb");

        assertEquals(Set.of("*.dkr.ecr.us-east-1.amazonaws.com", "logs.us-east-1.amazonaws.com",
                "inspector-scan.us-east-1.amazonaws.com"), VpcRouteSelection.interfaceEndpoints(REGION, "vpc",
                List.of(ecr, logs, dynamodb, inspectorScan())).keySet(), "DynamoDB has no interface private name");
        logs.setState("pending");
        ecr.setState("failed");
        assertEquals(Set.of("logs.us-east-1.amazonaws.com"), VpcRouteSelection.interfaceEndpoints(REGION, "vpc",
                List.of(ecr, logs)).keySet(), "the routes are there before the endpoint is available");
    }

    private void assertInterfaceRevoked(String installed) {
        assertFalse(installed.contains("10.0.1.21"), installed);
        assertFalse(installed.contains("dnat to " + BACKEND));
    }

    /** An inspector-scan Interface endpoint in another subnet of the caller's VPC. */
    private static VpcEndpoint inspectorScan() {
        VpcEndpoint endpoint = new VpcEndpoint();
        endpoint.setVpcEndpointId("vpce-interface");
        endpoint.setVpcId("vpc");
        endpoint.setServiceName("com.amazonaws." + REGION + ".inspector-scan");
        endpoint.setVpcEndpointType("Interface");
        endpoint.setRegion(REGION);
        endpoint.setPrivateDnsEnabled(true);
        endpoint.setSubnetIds(new ArrayList<>(List.of("subnet-first", "subnet-second")));
        endpoint.setInterfaceAddresses(Map.of("subnet-first", "10.0.1.21", "subnet-second", "10.0.3.21"));
        return endpoint;
    }

    private void assertRevoked(String installed) {
        assertTrue(installed.contains("egress ip daddr 192.0.2.3 counter drop"));
        assertTrue(installed.contains("\n192.0.2.3 dev eth1 scope link src 10.0.2."));
        assertTrue(installed.contains("flush chain ip floci_gateway_api destination"));
        assertFalse(installed.contains("dnat to " + BACKEND));
        assertFalse(installed.contains("insert rule inet floci_vpc_routes egress meta"));
    }

    private void register() {
        manager.register(new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, "vpc", "eni-lambda", LOGICAL,
                TRANSPORT, Set.of("sg"), List.of(), List.of(), false, Set.of(LOGICAL)), HELPER, List.of());
    }

    /** Another Lambda namespace of the subnet, on {@code transportNetwork}. */
    private void registerPeer(int index, String transportNetwork) {
        String helper = HELPER + index;
        String eniId = "eni-lambda" + index;
        String logical = "10.0.2.1" + index;
        String transport = "172.18.0.1" + index;
        NetworkInterface eni = new NetworkInterface();
        eni.setNetworkInterfaceId(eniId);
        eni.setVpcId("vpc");
        eni.setSubnetId("subnet");
        eni.setPrivateIpAddress(logical);
        when(ec2.describeNetworkInterfaces(ACCOUNT, REGION, List.of(eniId), Map.of()))
                .thenReturn(new NetworkInterfaceListResult(List.of(eni), null));
        when(docker.inspectContainerCmd(helper).exec().getNetworkSettings().getNetworks()).thenReturn(Map.of(
                "control", attachment(transportNetwork, transport), "vpc", attachment("vpc-network", logical)));
        ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
        ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
        String execId = "helper-exec" + index;
        when(created.getId()).thenReturn(execId);
        when(create.exec()).thenReturn(created);
        when(docker.execCreateCmd(helper)).thenReturn(create);
        doAnswer(invocation -> {
            String[] argv = (String[]) invocation.getRawArguments()[0];
            if (argv.length == 3 && "sh".equals(argv[0])) {
                scripts.add(argv[2]);
            }
            return create;
        }).when(create).withCmd(any(String[].class));
        when(docker.inspectExecCmd(execId).exec().getExitCodeLong()).thenReturn(0L);
        when(docker.execStartCmd(execId).exec(any())).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            String addresses = JSON.writeValueAsString(List.of(
                    Map.of("ifname", "eth0", "addr_info", List.of(Map.of("local", transport))),
                    Map.of("ifname", "eth1", "addr_info", List.of(Map.of("local", logical)))));
            callback.onNext(new Frame(StreamType.STDOUT, addresses.getBytes(StandardCharsets.UTF_8)));
            callback.onComplete();
            return callback;
        });
        manager.register(new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, "vpc", eniId, logical, transport,
                Set.of("sg"), List.of(), List.of(), false, Set.of(logical)), helper, List.of());
    }

    private String latest() {
        return scripts.getLast();
    }

    private static String compile(SecurityGroup group) {
        group.setGroupId("sg");
        return SecurityGroupNftCompiler.compile(new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, "vpc",
                "eni-lambda", LOGICAL, TRANSPORT, Set.of("sg"), List.of(group), List.of(), false, Set.of(LOGICAL)),
                List.of(), Map.of());
    }

    private static IpPermission egress(String cidr) {
        IpPermission permission = new IpPermission();
        permission.setIpProtocol("-1");
        IpRange range = new IpRange();
        range.setCidrIp(cidr);
        permission.getIpRanges().add(range);
        return permission;
    }

    private static RouteTable table(String id, String subnet) {
        RouteTable table = new RouteTable();
        table.setRouteTableId(id);
        table.setVpcId("vpc");
        Route local = new Route();
        local.setDestinationCidrBlock("10.0.0.0/16");
        local.setGatewayId("local");
        local.setState("active");
        table.setRoutes(new ArrayList<>(List.of(local)));
        List<RouteTableAssociation> associations = new ArrayList<>();
        if (subnet != null) {
            RouteTableAssociation association = new RouteTableAssociation();
            association.setSubnetId(subnet);
            association.setAssociationState("associated");
            associations.add(association);
        }
        table.setAssociations(associations);
        return table;
    }

    private static VpcEndpoint gatewayEndpoint(String service, String table) {
        VpcEndpoint endpoint = new VpcEndpoint();
        endpoint.setVpcEndpointId("vpce-gateway");
        endpoint.setVpcId("vpc");
        endpoint.setServiceName(service);
        endpoint.setVpcEndpointType("Gateway");
        endpoint.setRegion(REGION);
        endpoint.setRouteTableIds(new ArrayList<>(List.of(table)));
        return endpoint;
    }

    private static ContainerNetwork attachment(String network, String address) {
        return JSON.convertValue(Map.of("NetworkID", network, "IPAddress", address), ContainerNetwork.class);
    }
}
