package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AssignIpv6AddressesRequest;
import software.amazon.awssdk.services.ec2.model.AssignIpv6AddressesResponse;
import software.amazon.awssdk.services.ec2.model.AssignPrivateIpAddressesRequest;
import software.amazon.awssdk.services.ec2.model.CreateNetworkInterfaceRequest;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceIpv4Prefix;
import software.amazon.awssdk.services.ec2.model.InstanceIpv6Prefix;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterface;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.Ipv4PrefixSpecification;
import software.amazon.awssdk.services.ec2.model.Ipv6PrefixSpecification;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ec2.model.SubnetCidrReservationType;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** IPv4 and IPv6 prefixes given to and taken from network interfaces. */
@QuarkusTest
class Ec2InterfacePrefixIntegrationTest {
    private static final String ACCOUNT = "555566668171";
    private static final Region REGION = Region.US_WEST_2;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    Ec2Service service;

    private Ec2Client ec2;
    private String subnet;
    /** The first four groups of the subnet's IPv6 block. */
    private String ipv6;

    @Test
    void anInterfaceGetsAndGivesBackIpv4Prefixes() {
        network("10.172.0.0/24");
        String eni = create(request -> request.privateIpAddress("10.172.0.40")
                .ipv4Prefixes(prefix -> prefix.ipv4Prefix("10.172.0.64/28")));
        assertEquals(List.of("10.172.0.64/28"), ipv4Prefixes(eni));

        assertEquals(List.of("10.172.0.96/28"),
                assignIpv4(eni, request -> request.ipv4Prefixes("10.172.0.64/28", "10.172.0.96/28")));
        // The first block holds addresses AWS reserves, and the third the interface's own.
        assertEquals(List.of("10.172.0.16/28", "10.172.0.48/28"),
                assignIpv4(eni, request -> request.ipv4PrefixCount(2)));
        assertEquals(List.of("10.172.0.64/28", "10.172.0.96/28", "10.172.0.16/28", "10.172.0.48/28"),
                ipv4Prefixes(eni));
        assertEquals(251 - 1 - 4 * 16, ec2.describeSubnets(request -> request.subnetIds(subnet)).subnets().getFirst()
                .availableIpAddressCount());

        ec2.unassignPrivateIpAddresses(request -> request.networkInterfaceId(eni)
                .ipv4Prefixes("10.172.0.64/28", "10.172.0.16/28"));
        assertEquals(List.of("10.172.0.96/28", "10.172.0.48/28"), ipv4Prefixes(eni));
        assertEquals("10.172.0.70",
                describe(create(request -> request.privateIpAddress("10.172.0.70"))).privateIpAddress());
    }

    @Test
    void aPrefixAndAnAddressNeverOverlap() {
        network("10.172.0.0/26");
        String eni = create(request -> request.ipv4PrefixCount(1));
        assertEquals(List.of("10.172.0.16/28"), ipv4Prefixes(eni));
        create(request -> request.privateIpAddress("10.172.0.33"));

        refusedIpv4("InvalidIPAddress.InUse", eni, request -> request.ipv4Prefixes("10.172.0.32/28"));
        refusedIpv4("InvalidIPAddress.InUse", eni, request -> request.ipv4Prefixes("10.172.0.48/28"));
        refusedIpv4("InsufficientCidrBlocks", eni, request -> request.ipv4PrefixCount(1));
        refusedIpv4("InvalidParameterValue", eni, request -> request.privateIpAddresses("10.172.0.20"));
        // 59 assignable addresses, of which 16 are the prefix and two the interfaces' own.
        assertEquals(41, assign(eni, request -> request.secondaryPrivateIpAddressCount(41)).size());
        assertTrue(describe(eni).privateIpAddresses().stream()
                .noneMatch(address -> InterfacePrefixes.IPV4.occupied(List.of(), List.of(address.privateIpAddress()))
                        .contains("10.172.0.16/28")));
        refusedIpv4("InsufficientFreeAddressesInSubnet", eni, request -> request.secondaryPrivateIpAddressCount(1));
        assertEquals(List.of("10.172.0.16/28"), ipv4Prefixes(eni));
    }

    @Test
    void aRequestThatCannotBeMetChangesNothing() {
        network("10.172.0.0/24");
        String eni = create(request -> request.privateIpAddress("10.172.0.40"));

        refusedIpv4("InvalidParameterValue", eni, request -> request.ipv4Prefixes("10.172.0.64/27"));
        refusedIpv4("InvalidParameterValue", eni, request -> request.ipv4Prefixes("10.172.1.64/28"));
        refusedIpv4("InvalidParameterValue", eni, request -> request.ipv4PrefixCount(-1));
        refusedIpv4("InvalidParameterCombination", eni,
                request -> request.ipv4Prefixes("10.172.0.64/28").ipv4PrefixCount(1));
        refusedIpv4("PrivateIpAddressLimitExceeded", eni, request -> request.ipv4PrefixCount(1000));
        refusedIpv4("InsufficientCidrBlocks", eni, request -> request.ipv4PrefixCount(14));
        refusedIpv4("InvalidIPAddress.InUse", eni,
                request -> request.privateIpAddresses("10.172.0.65").ipv4Prefixes("10.172.0.64/28"));
        assertAwsError("InvalidParameterValue", 400, () -> ec2.unassignPrivateIpAddresses(request ->
                request.networkInterfaceId(eni).ipv4Prefixes("10.172.0.64/28")));
        refusedIpv6("InvalidParameterValue", eni, request -> request.ipv6Prefixes(ipv6 + ":1::/64"));
        refusedIpv6("InvalidParameterValue", eni, request -> request.ipv6Prefixes("2001:db8:0:0:1::/80"));
        refusedIpv6("InvalidParameterCombination", eni,
                request -> request.ipv6Prefixes(ipv6 + ":1::/80").ipv6PrefixCount(1));
        refusedIpv6("InvalidParameterValue", eni, request -> request.ipv6PrefixCount(1000));

        assertEquals(List.of(), ipv4Prefixes(eni));
        assertEquals(List.of(), ipv6Prefixes(eni));
        assertEquals(1, describe(eni).privateIpAddresses().size());
    }

    @Test
    void aNewInterfaceTakesPrefixesOrAddressesOfAFamily() {
        network("10.172.0.0/24");

        for (Consumer<CreateNetworkInterfaceRequest.Builder> both : List
                .<Consumer<CreateNetworkInterfaceRequest.Builder>>of(
                        request -> request.ipv4PrefixCount(1).secondaryPrivateIpAddressCount(1),
                        request -> request.ipv4PrefixCount(1)
                                .privateIpAddresses(address -> address.privateIpAddress("10.172.0.40").primary(true)),
                        request -> request.ipv4PrefixCount(1)
                                .ipv4Prefixes(prefix -> prefix.ipv4Prefix("10.172.0.64/28")),
                        request -> request.ipv6PrefixCount(1).ipv6AddressCount(1),
                        request -> request.ipv6PrefixCount(1)
                                .ipv6Addresses(address -> address.ipv6Address(ipv6 + "::10")))) {
            assertAwsError("InvalidParameterCombination", 400, () -> create(both));
        }
        NetworkInterface made = describe(create(request -> request.ipv4PrefixCount(1).ipv6PrefixCount(2)));
        assertEquals(List.of("10.172.0.16/28"),
                made.ipv4Prefixes().stream().map(Ipv4PrefixSpecification::ipv4Prefix).toList());
        assertEquals(List.of(ipv6 + ":1::/80", ipv6 + ":2::/80"),
                made.ipv6Prefixes().stream().map(Ipv6PrefixSpecification::ipv6Prefix).toList());
        assertEquals(List.of(), made.ipv6Addresses());
    }

    @Test
    void anInterfaceGetsAndGivesBackIpv6Prefixes() {
        network("10.172.0.0/24");
        String eni = create(request -> request.ipv6Addresses(address -> address.ipv6Address(ipv6 + ":1::7")));

        refusedIpv6("InvalidIPAddress.InUse", eni, request -> request.ipv6Prefixes(ipv6 + ":1::/80"));
        AssignIpv6AddressesResponse both = assignIpv6(eni,
                request -> request.ipv6Addresses(ipv6 + ":9::9").ipv6Prefixes(ipv6 + ":3::/80"));
        assertEquals(List.of(ipv6 + ":9::9"), both.assignedIpv6Addresses());
        assertEquals(List.of(ipv6 + ":3::/80"), both.assignedIpv6Prefixes());
        assertEquals(List.of(ipv6 + ":2::/80", ipv6 + ":4::/80"),
                assignIpv6(eni, request -> request.ipv6PrefixCount(2)).assignedIpv6Prefixes());
        refusedIpv6("InvalidIPAddress.InUse", eni, request -> request.ipv6Addresses(ipv6 + ":3::1"));
        assertEquals(List.of(ipv6 + ":3::/80", ipv6 + ":2::/80", ipv6 + ":4::/80"), ipv6Prefixes(eni));

        assertEquals(List.of(ipv6 + ":3::/80"), ec2.unassignIpv6Addresses(request -> request.networkInterfaceId(eni)
                .ipv6Prefixes(ipv6 + ":3::/80", ipv6 + ":8::/80")).unassignedIpv6Prefixes());
        assertEquals(List.of(ipv6 + ":2::/80", ipv6 + ":4::/80"), ipv6Prefixes(eni));
        assertEquals(2, describe(eni).ipv6Addresses().size());
        assertEquals(List.of(ipv6 + ":3::1"),
                assignIpv6(eni, request -> request.ipv6Addresses(ipv6 + ":3::1")).assignedIpv6Addresses());
    }

    @Test
    void prefixesComeFromAReservationForThem() {
        network("10.172.0.0/24");
        reserve("10.172.0.16/28", SubnetCidrReservationType.EXPLICIT);
        assertEquals(List.of("10.172.0.32/28"), ipv4Prefixes(create(request -> request.ipv4PrefixCount(1))));
        reserve("10.172.0.128/27", SubnetCidrReservationType.PREFIX);
        String eni = create(request -> request.ipv4PrefixCount(1));
        assertEquals(List.of("10.172.0.128/28"), ipv4Prefixes(eni));

        assertEquals(List.of("10.172.0.144/28"), assignIpv4(eni, request -> request.ipv4PrefixCount(1)));
        refusedIpv4("InsufficientCidrBlocks", eni, request -> request.ipv4PrefixCount(1));
        assertEquals(List.of("10.172.0.16/28"),
                assignIpv4(eni, request -> request.ipv4Prefixes("10.172.0.16/28")));
    }

    @Test
    void theInterfaceOfAnInstanceShowsItsPrefixes() {
        network("10.172.0.0/24");
        // A t3.micro interface holds two private addresses.
        Instance launched = ec2.runInstances(request -> request.imageId("ami-amazonlinux2023")
                .instanceType(InstanceType.T3_MICRO).minCount(1).maxCount(1).subnetId(subnet)).instances().getFirst();
        cleanup.register(() -> ec2.terminateInstances(request -> request.instanceIds(launched.instanceId())));
        String eni = launched.networkInterfaces().getFirst().networkInterfaceId();

        String ipv4Prefix = assignIpv4(eni, request -> request.ipv4PrefixCount(1)).getFirst();
        refusedIpv4("PrivateIpAddressLimitExceeded", eni, request -> request.secondaryPrivateIpAddressCount(1));
        String ipv6Prefix = assignIpv6(eni, request -> request.ipv6PrefixCount(1)).assignedIpv6Prefixes().getFirst();

        InstanceNetworkInterface held = byFilter("network-interface.ipv6-prefixes.ipv6-prefix", ipv6Prefix)
                .networkInterfaces().getFirst();
        assertEquals(List.of(ipv4Prefix), held.ipv4Prefixes().stream().map(InstanceIpv4Prefix::ipv4Prefix).toList());
        assertEquals(List.of(ipv6Prefix), held.ipv6Prefixes().stream().map(InstanceIpv6Prefix::ipv6Prefix).toList());
        assertEquals(launched.instanceId(),
                byFilter("network-interface.ipv4-prefixes.ipv4-prefix", ipv4Prefix).instanceId());
        assertEquals(ipv4Prefix, metadata(launched).get("ipv4-prefix"));
        assertEquals(ipv6Prefix, metadata(launched).get("ipv6-prefix"));

        ec2.unassignPrivateIpAddresses(request -> request.networkInterfaceId(eni).ipv4Prefixes(ipv4Prefix));
        ec2.unassignIpv6Addresses(request -> request.networkInterfaceId(eni).ipv6Prefixes(ipv6Prefix));
        assertFalse(metadata(launched).containsKey("ipv4-prefix"));
        assertFalse(metadata(launched).containsKey("ipv6-prefix"));
    }

    @Test
    void anAttachedInterfaceKeepsItsPrefixesUntilItIsDeleted() {
        network("10.172.0.0/24");
        String eni = create(request -> request.ipv4Prefixes(prefix -> prefix.ipv4Prefix("10.172.0.64/28"))
                .ipv6Prefixes(prefix -> prefix.ipv6Prefix(ipv6 + ":5::/80")));
        Instance launched = ec2.runInstances(request -> request.imageId("ami-amazonlinux2023")
                .instanceType(InstanceType.T3_MICRO).minCount(1).maxCount(1).networkInterfaces(primary -> primary
                        .deviceIndex(0).networkInterfaceId(eni))).instances().getFirst();
        cleanup.register(() -> ec2.terminateInstances(request -> request.instanceIds(launched.instanceId())));

        InstanceNetworkInterface held = byFilter("instance-id", launched.instanceId()).networkInterfaces().getFirst();
        assertEquals("10.172.0.64/28", held.ipv4Prefixes().getFirst().ipv4Prefix());
        assertEquals(ipv6 + ":5::/80", held.ipv6Prefixes().getFirst().ipv6Prefix());

        ec2.terminateInstances(request -> request.instanceIds(launched.instanceId()));
        assertEquals(List.of("10.172.0.64/28"), ipv4Prefixes(eni));
        String other = create(request -> { });
        refusedIpv4("InvalidIPAddress.InUse", other, request -> request.ipv4Prefixes("10.172.0.64/28"));
        refusedIpv6("InvalidIPAddress.InUse", other, request -> request.ipv6Prefixes(ipv6 + ":5::/80"));
        ec2.deleteNetworkInterface(request -> request.networkInterfaceId(eni));
        assertEquals(List.of("10.172.0.64/28"), assignIpv4(other, request -> request.ipv4Prefixes("10.172.0.64/28")));
        assertEquals(List.of(ipv6 + ":5::/80"),
                assignIpv6(other, request -> request.ipv6Prefixes(ipv6 + ":5::/80")).assignedIpv6Prefixes());
    }

    private Map<String, String> metadata(Instance launched) {
        return service.networkMetadata(service.findInstanceForAccount(ACCOUNT, REGION.id(), launched.instanceId())
                .orElseThrow()).values().iterator().next();
    }

    private Instance byFilter(String name, String value) {
        return ec2.describeInstances(request -> request.filters(Filter.builder().name(name).values(value).build()))
                .reservations().getFirst().instances().getFirst();
    }

    private void reserve(String cidr, SubnetCidrReservationType type) {
        ec2.createSubnetCidrReservation(request -> request.subnetId(subnet).cidr(cidr).reservationType(type));
    }

    private List<String> ipv4Prefixes(String eni) {
        return describe(eni).ipv4Prefixes().stream().map(Ipv4PrefixSpecification::ipv4Prefix).toList();
    }

    private List<String> ipv6Prefixes(String eni) {
        return describe(eni).ipv6Prefixes().stream().map(Ipv6PrefixSpecification::ipv6Prefix).toList();
    }

    private void refusedIpv4(String code, String eni, Consumer<AssignPrivateIpAddressesRequest.Builder> request) {
        assertAwsError(code, 400, () -> assignIpv4(eni, request));
    }

    private void refusedIpv6(String code, String eni, Consumer<AssignIpv6AddressesRequest.Builder> request) {
        assertAwsError(code, 400, () -> assignIpv6(eni, request));
    }

    private List<String> assignIpv4(String eni, Consumer<AssignPrivateIpAddressesRequest.Builder> extra) {
        return ec2.assignPrivateIpAddresses(request -> extra.accept(request.networkInterfaceId(eni)))
                .assignedIpv4Prefixes().stream().map(Ipv4PrefixSpecification::ipv4Prefix).toList();
    }

    private List<String> assign(String eni, Consumer<AssignPrivateIpAddressesRequest.Builder> extra) {
        return ec2.assignPrivateIpAddresses(request -> extra.accept(request.networkInterfaceId(eni)))
                .assignedPrivateIpAddresses().stream().map(address -> address.privateIpAddress()).toList();
    }

    private AssignIpv6AddressesResponse assignIpv6(String eni, Consumer<AssignIpv6AddressesRequest.Builder> extra) {
        return ec2.assignIpv6Addresses(request -> extra.accept(request.networkInterfaceId(eni)));
    }

    private void network(String subnetBlock) {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION);
        cleanup.register(ec2::close);
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.172.0.0/16").amazonProvidedIpv6CidrBlock(true))
                .vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(request -> request.vpcId(vpc)));
        String vpcBlock = ec2.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock();
        // The second /64 of the VPC's /56, whose fourth group is never zero.
        String block = IpamCidrs.firstFreeBlock(List.of(vpcBlock), List.of(IpamCidrs.firstBlock(vpcBlock, 64)), 64);
        ipv6 = block.substring(0, block.indexOf("::/64"));
        subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock(subnetBlock).ipv6CidrBlock(block))
                .subnet().subnetId();
        String made = subnet;
        cleanup.register(() -> ec2.deleteSubnet(request -> request.subnetId(made)));
    }

    private String create(Consumer<CreateNetworkInterfaceRequest.Builder> extra) {
        String eni = ec2.createNetworkInterface(request -> extra.accept(request.subnetId(subnet)))
                .networkInterface().networkInterfaceId();
        cleanup.register(() -> {
            if (!ec2.describeNetworkInterfaces(request -> request.filters(Filter.builder().name("network-interface-id")
                    .values(eni).build())).networkInterfaces().isEmpty()) {
                ec2.deleteNetworkInterface(request -> request.networkInterfaceId(eni));
            }
        });
        return eni;
    }

    private NetworkInterface describe(String eni) {
        return ec2.describeNetworkInterfaces(request -> request.networkInterfaceIds(eni)).networkInterfaces()
                .getFirst();
    }
}
