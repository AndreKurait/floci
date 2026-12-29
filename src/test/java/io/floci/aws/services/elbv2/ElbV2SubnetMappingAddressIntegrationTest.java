package io.floci.aws.services.elbv2;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Address;
import software.amazon.awssdk.services.ec2.model.AllocateAddressResponse;
import software.amazon.awssdk.services.ec2.model.NatGatewayState;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.AvailabilityZone;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerAddress;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancerNotFoundException;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.SubnetMapping;

import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The static addresses that <a href="https://docs.aws.amazon.com/elasticloadbalancing/latest/APIReference/API_SubnetMapping.html">
 * {@code SubnetMappings}</a> give a Network Load Balancer. AWS's answers are recorded for
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/elbv2/check_set_subnets_allocation_id_not_found_fails.py">
 * SetSubnets with an unknown Elastic IP</a> and
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2__elbv2/check_elastic_ip_subnet_mapping_rejected_for_an_application_load_balancer.py">
 * CreateLoadBalancer with Elastic IPs</a> of both types.
 */
@QuarkusTest
class ElbV2SubnetMappingAddressIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String INVALID = "InvalidConfigurationRequest";
    private static final String A = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
    private static final String B = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = "mapped-" + UUID.randomUUID().toString().substring(0, 8);

    private final ElasticLoadBalancingV2Client elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(),
            ACCOUNT, Region.US_EAST_1);

    @AfterEach
    void close() {
        elb.close();
    }

    @Test
    void aNetworkLoadBalancerReportsItsElasticIpsAndKeepsThemWhenAnUnknownOneIsRefused() {
        AllocateAddressResponse first = elasticIp();
        AllocateAddressResponse second = elasticIp();
        List<SubnetMapping> mappings = List.of(mapping(A, first), mapping(B, second));

        LoadBalancer created = create(name, "network", "internet-facing", mappings);

        Map<String, LoadBalancerAddress> expected = Map.of(A, address(first), B, address(second));
        assertEquals(expected, addresses(created.availabilityZones()));
        assertEquals(expected, addresses(zones(created)));

        String unknown = "eipalloc-0123456789abcdef0";
        AwsServiceException refusal = assertThrows(AwsServiceException.class,
                () -> move(created, List.of(mapping(A, unknown), mapping(B, second))));
        assertEquals("AllocationIdNotFound", refusal.awsErrorDetails().errorCode());
        String message = refusal.awsErrorDetails().errorMessage();
        assertTrue(message.startsWith("The allocation ID '" + unknown + "' does not exist (Service: AmazonEC2; Status"
                + " Code: 400; Error Code: InvalidAllocationID.NotFound; Request ID: "), message);
        assertTrue(message.endsWith("; Proxy: null)"), message);
        assertEquals(expected, addresses(zones(created)));

        assertEquals(expected, addresses(move(created, mappings)));
        assertEquals(expected, addresses(zones(created)));
    }

    /** EC2 does not give the address to another resource until the load balancer has left it. */
    @Test
    void anElasticIpBelongsToTheLoadBalancerUntilItLeavesIt() {
        AllocateAddressResponse first = elasticIp();
        AllocateAddressResponse second = elasticIp();
        assertNull(described(first).associationId());
        LoadBalancer balancer = create(name, "network", "internet-facing", List.of(mapping(A, first)));

        String association = described(first).associationId();
        assertTrue(association.startsWith("eipassoc-"), association);
        assertEquals(List.of(first.allocationId()), ec2(client -> client.describeAddresses(request -> request.filters(
                filter -> filter.name("association-id").values(association))).addresses().stream()
                .map(Address::allocationId).toList()));
        refused("InvalidIPAddress.InUse", "Address " + first.publicIp() + " is in use.", () -> release(first));
        refused("InvalidParameterValue", null, () -> ec2(client -> client.disassociateAddress(
                request -> request.associationId(association))));
        String eni = networkInterface(A, null);
        refused("Resource.AlreadyAssociated", null, () -> ec2(client -> client.associateAddress(
                request -> request.allocationId(first.allocationId()).networkInterfaceId(eni))));
        assertEquals(NatGatewayState.FAILED, ec2(client -> client.createNatGateway(
                request -> request.subnetId(A).allocationId(first.allocationId())).natGateway().state()));
        refused("ResourceInUse", "The allocation IDs are not available for use",
                () -> create(name + "-2", "network", "internet-facing", List.of(mapping(A, first))));

        assertEquals(Map.of(A, address(first)), addresses(elb.setSubnets(request -> request
                .loadBalancerArn(balancer.loadBalancerArn()).subnets(A, B)).availabilityZones()));
        assertEquals(association, described(first).associationId());

        assertEquals(Map.of(A, address(second)), addresses(move(balancer, List.of(mapping(A, second)))));
        assertNull(described(first).associationId());
        release(first);

        delete(balancer);
        assertNull(described(second).associationId());
        release(second);
    }

    @Test
    void anElasticIpOnlySuitsAnInternetFacingNetworkLoadBalancer() {
        AllocateAddressResponse first = elasticIp();
        AllocateAddressResponse second = elasticIp();
        refused(INVALID, "Elastic IPs are not supported for load balancers with type 'application'",
                () -> create(name, "application", "internet-facing", List.of(mapping(A, first), mapping(B, second))));
        refused(INVALID, "Elastic IPs are not supported for load balancers with scheme 'internal'",
                () -> create(name, "network", "internal", List.of(mapping(A, first))));
        refused("ValidationError", null,
                () -> create(name, "network", "internet-facing", List.of(mapping(A, first), mapping(B, first))));
        assertThrows(LoadBalancerNotFoundException.class,
                () -> elb.describeLoadBalancers(request -> request.names(name)));
        release(first);
        release(second);
    }

    @Test
    void anInternalNetworkLoadBalancerTakesPrivateAddressesOfItsSubnets() {
        String vpc = vpc(false);
        String subnet = subnet(vpc, "10.96.1.0/24", null);
        networkInterface(subnet, "10.96.1.9");
        refused(INVALID, "You can only specify private IPv4 addresses for Network Load Balancers with scheme"
                + " 'internal'.",
                () -> create(name, "network", "internet-facing", List.of(internal(subnet, "10.96.1.8"))));
        for (String unusable : List.of("10.96.2.8", "10.96.1.1", "no-address")) {
            refused(INVALID, null, () -> create(name, "network", "internal", List.of(internal(subnet, unusable))));
        }
        refused("ResourceInUse", "Address 10.96.1.9 is in use.",
                () -> create(name, "network", "internal", List.of(internal(subnet, "10.96.1.9"))));

        LoadBalancer balancer = create(name, "network", "internal", List.of(internal(subnet, "10.96.1.8")));
        assertEquals(Map.of(subnet, LoadBalancerAddress.builder().privateIPv4Address("10.96.1.8").build()),
                addresses(zones(balancer)));
        refused("ResourceInUse", "Address 10.96.1.8 is in use.",
                () -> create(name + "-2", "network", "internal", List.of(internal(subnet, "10.96.1.8"))));

        move(balancer, List.of(internal(subnet, "10.96.1.10")));
        assertEquals(Map.of(subnet, LoadBalancerAddress.builder().privateIPv4Address("10.96.1.10").build()),
                addresses(zones(balancer)));
    }

    /** The first address that EC2 would take from the smallest subnet is the load balancer's until it leaves it. */
    @Test
    void ec2DoesNotGiveAwayAPrivateAddressOfALoadBalancer() {
        String subnet = subnet(vpc(false), "10.96.1.0/28", null);
        LoadBalancer balancer = create(name, "network", "internal", List.of(internal(subnet, "10.96.1.4")));

        assertEquals(10, freeAddresses(subnet));
        refused("InvalidIPAddress.InUse", "Address 10.96.1.4 is in use.",
                () -> networkInterface(subnet, "10.96.1.4"));
        for (int address = 0; address < 10; address++) {
            networkInterface(subnet, null);
        }
        assertEquals(0, freeAddresses(subnet));
        assertThrows(AwsServiceException.class, () -> networkInterface(subnet, null));

        delete(balancer);
        assertEquals(1, freeAddresses(subnet));
        networkInterface(subnet, "10.96.1.4");
    }

    @Test
    void ec2DoesNotGiveAwayAnIpv6AddressOfALoadBalancer() {
        Ipv6Subnet subnet = ipv6Subnet();
        String address = subnet.address("::1234");
        LoadBalancer balancer = elb.createLoadBalancer(request -> request.name(name).type("network")
                .ipAddressType("dualstack").subnetMappings(ipv6(subnet.id(), address))).loadBalancers().getFirst();
        cleanup.register(() -> delete(balancer));
        String eni = networkInterface(subnet.id(), null);
        String association = ec2(client -> client.describeSubnets(request -> request.subnetIds(subnet.id())).subnets()
                .getFirst().ipv6CidrBlockAssociationSet().getFirst().associationId());

        refused("InvalidIPAddress.InUse", "Address " + address + " is in use.", () -> ec2(client ->
                client.assignIpv6Addresses(request -> request.networkInterfaceId(eni).ipv6Addresses(address))));
        refused("DependencyViolation", null, () -> ec2(client -> client.disassociateSubnetCidrBlock(
                request -> request.associationId(association))));

        elb.setSubnets(request -> request.loadBalancerArn(balancer.loadBalancerArn())
                .subnetMappings(ipv6(subnet.id(), subnet.address("::1235"))));
        assertEquals(List.of(address), ec2(client -> client.assignIpv6Addresses(request -> request
                .networkInterfaceId(eni).ipv6Addresses(address)).assignedIpv6Addresses()));
    }

    private static int freeAddresses(String subnet) {
        return ec2(client -> client.describeSubnets(request -> request.subnetIds(subnet)).subnets().getFirst()
                .availableIpAddressCount());
    }

    @Test
    void aDualstackNetworkLoadBalancerTakesAnIpv6AddressOfItsSubnet() {
        Ipv6Subnet subnet = ipv6Subnet();
        List<SubnetMapping> mappings = List.of(ipv6(subnet.id(), subnet.address("::1234")));
        refused(INVALID, null, () -> create(name, "network", "internet-facing", mappings));
        refused(INVALID, null, () -> elb.createLoadBalancer(request -> request.name(name).type("network")
                .ipAddressType("dualstack").subnetMappings(ipv6(subnet.id(), "2001:db8::1"))));

        LoadBalancer balancer = elb.createLoadBalancer(request -> request.name(name).type("network")
                .ipAddressType("dualstack").subnetMappings(mappings)).loadBalancers().getFirst();
        cleanup.register(() -> delete(balancer));

        assertEquals(subnet.has("::1234"), addresses(zones(balancer)));
        assertEquals(balancer.loadBalancerArn(), elb.createLoadBalancer(request -> request.name(name).type("network")
                .ipAddressType("dualstack").subnetMappings(ipv6(subnet.id(), subnet.address(":0:0:0:1234"))))
                .loadBalancers().getFirst().loadBalancerArn());
    }

    /** SetSubnets can make the load balancer dualstack, and one that is ipv4 again only keeps the address on record. */
    @Test
    void theIpAddressTypeDecidesWhetherANetworkLoadBalancerHasItsIpv6Address() {
        Ipv6Subnet subnet = ipv6Subnet();
        LoadBalancer balancer = create(name, "network", "internet-facing",
                List.of(SubnetMapping.builder().subnetId(subnet.id()).build()));
        String arn = balancer.loadBalancerArn();
        refused(INVALID, null, () -> move(balancer, List.of(ipv6(subnet.id(), subnet.address("::1234")))));

        assertEquals(subnet.has("::1234"), addresses(elb.setSubnets(request -> request.loadBalancerArn(arn)
                .ipAddressType("dualstack").subnetMappings(ipv6(subnet.id(), subnet.address("::1234"))))
                .availabilityZones()));

        elb.setIpAddressType(request -> request.loadBalancerArn(arn).ipAddressType("ipv4"));
        assertEquals(Map.of(), addresses(zones(balancer)));
        elb.setSubnets(request -> request.loadBalancerArn(arn).subnets(subnet.id()));
        assertEquals(Map.of(), addresses(zones(balancer)));

        elb.setIpAddressType(request -> request.loadBalancerArn(arn).ipAddressType("dualstack"));
        assertEquals(subnet.has("::1234"), addresses(zones(balancer)));
    }

    /** The addresses are among the settings that a repeated create has to name again. */
    @Test
    void aRepeatedCreateReturnsTheLoadBalancerOnlyWithTheSameAddresses() {
        AllocateAddressResponse first = elasticIp();
        AllocateAddressResponse second = elasticIp();
        LoadBalancer balancer = create(name, "network", "internet-facing", List.of(mapping(A, first)));

        assertEquals(balancer.loadBalancerArn(), elb.createLoadBalancer(request -> request.name(name).type("network")
                .subnetMappings(mapping(A, first))).loadBalancers().getFirst().loadBalancerArn());
        refused("DuplicateLoadBalancerName", null, () -> elb.createLoadBalancer(request -> request.name(name)
                .type("network").subnetMappings(mapping(A, second))));
        refused("DuplicateLoadBalancerName", null, () -> elb.createLoadBalancer(request -> request.name(name)
                .type("network").subnets(A)));
    }

    private static void refused(String code, String message, Executable request) {
        AwsServiceException refusal = assertThrows(AwsServiceException.class, request);
        assertEquals(code, refusal.awsErrorDetails().errorCode(), refusal.getMessage());
        if (message != null) {
            assertEquals(message, refusal.awsErrorDetails().errorMessage());
        }
        assertEquals(400, refusal.statusCode());
    }

    private static SubnetMapping mapping(String subnet, AllocateAddressResponse elasticIp) {
        return mapping(subnet, elasticIp.allocationId());
    }

    private static SubnetMapping mapping(String subnet, String allocation) {
        return SubnetMapping.builder().subnetId(subnet).allocationId(allocation).build();
    }

    private static SubnetMapping internal(String subnet, String address) {
        return SubnetMapping.builder().subnetId(subnet).privateIPv4Address(address).build();
    }

    private static SubnetMapping ipv6(String subnet, String address) {
        return SubnetMapping.builder().subnetId(subnet).iPv6Address(address).build();
    }

    private static LoadBalancerAddress address(AllocateAddressResponse elasticIp) {
        return LoadBalancerAddress.builder().ipAddress(elasticIp.publicIp()).allocationId(elasticIp.allocationId())
                .build();
    }

    /** The address of each zone that has one, by subnet. */
    private static Map<String, LoadBalancerAddress> addresses(List<AvailabilityZone> zones) {
        assertNotEquals(List.of(), zones);
        return zones.stream().filter(AvailabilityZone::hasLoadBalancerAddresses).collect(
                Collectors.toMap(AvailabilityZone::subnetId, zone -> zone.loadBalancerAddresses().getFirst()));
    }

    private List<AvailabilityZone> zones(LoadBalancer balancer) {
        return elb.describeLoadBalancers(request -> request.loadBalancerArns(balancer.loadBalancerArn()))
                .loadBalancers().getFirst().availabilityZones();
    }

    private List<AvailabilityZone> move(LoadBalancer balancer, List<SubnetMapping> mappings) {
        return elb.setSubnets(request -> request.loadBalancerArn(balancer.loadBalancerArn())
                .subnetMappings(mappings)).availabilityZones();
    }

    private LoadBalancer create(String balancer, String type, String scheme, List<SubnetMapping> mappings) {
        LoadBalancer created = elb.createLoadBalancer(request -> request.name(balancer).type(type).scheme(scheme)
                .subnetMappings(mappings)).loadBalancers().getFirst();
        cleanup.register(() -> delete(created));
        return created;
    }

    /** Of a load balancer that is gone as well, as on AWS. */
    private static void delete(LoadBalancer balancer) {
        try (ElasticLoadBalancingV2Client client = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(),
                ACCOUNT, Region.US_EAST_1)) {
            client.deleteLoadBalancer(request -> request.loadBalancerArn(balancer.loadBalancerArn()));
        }
    }

    private AllocateAddressResponse elasticIp() {
        AllocateAddressResponse allocated = ec2(client -> client.allocateAddress(request -> request.domain("vpc")));
        cleanup.register(() -> ec2(client -> client.describeAddresses(request -> request.filters(
                filter -> filter.name("allocation-id").values(allocated.allocationId()))).addresses().stream()
                .map(address -> client.releaseAddress(request -> request.allocationId(address.allocationId())))
                .toList()));
        return allocated;
    }

    private static Address described(AllocateAddressResponse elasticIp) {
        return ec2(client -> client.describeAddresses(request -> request.allocationIds(elasticIp.allocationId())))
                .addresses().getFirst();
    }

    private static void release(AllocateAddressResponse elasticIp) {
        ec2(client -> client.releaseAddress(request -> request.allocationId(elasticIp.allocationId())));
    }

    private String vpc(boolean ipv6) {
        String vpc = ec2(client -> client.createVpc(request -> request.cidrBlock("10.96.0.0/16")
                .amazonProvidedIpv6CidrBlock(ipv6)).vpc().vpcId());
        cleanup.register(() -> ec2(client -> client.deleteVpc(request -> request.vpcId(vpc))));
        return vpc;
    }

    /** In the VPC's second block: the fourth group of the first can be zero, and its text then has only three. */
    private Ipv6Subnet ipv6Subnet() {
        String vpc = vpc(true);
        String block = ec2(client -> client.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock());
        ShortBuffer groups = ByteBuffer.wrap(InetAddress.ofLiteral(block.replace("/56", "")).getAddress())
                .asShortBuffer();
        String prefix = "%x:%x:%x:%x".formatted(groups.get(0), groups.get(1), groups.get(2),
                (short) (groups.get(3) + 1));
        return new Ipv6Subnet(subnet(vpc, "10.96.1.0/24", prefix + "::/64"), prefix);
    }

    /** A subnet with an IPv6 block, and the first half of its addresses. */
    private record Ipv6Subnet(String id, String prefix) {

        private String address(String suffix) {
            return prefix + suffix;
        }

        private Map<String, LoadBalancerAddress> has(String suffix) {
            return Map.of(id, LoadBalancerAddress.builder().iPv6Address(address(suffix)).build());
        }
    }

    private String subnet(String vpc, String cidr, String ipv6) {
        String subnet = ec2(client -> client.createSubnet(request -> request.vpcId(vpc).cidrBlock(cidr)
                .ipv6CidrBlock(ipv6)).subnet().subnetId());
        cleanup.register(() -> ec2(client -> client.deleteSubnet(request -> request.subnetId(subnet))));
        return subnet;
    }

    private String networkInterface(String subnet, String address) {
        String eni = ec2(client -> client.createNetworkInterface(request -> request.subnetId(subnet)
                .privateIpAddress(address)).networkInterface().networkInterfaceId());
        cleanup.register(() -> ec2(client -> client.deleteNetworkInterface(
                request -> request.networkInterfaceId(eni))));
        return eni;
    }

    private static <T> T ec2(Function<Ec2Client, T> call) {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            return call.apply(client);
        }
    }
}
