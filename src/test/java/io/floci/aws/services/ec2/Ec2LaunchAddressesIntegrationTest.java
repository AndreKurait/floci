package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DefaultTargetCapacityType;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.FleetType;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceIpv4Prefix;
import software.amazon.awssdk.services.ec2.model.InstanceIpv6Address;
import software.amazon.awssdk.services.ec2.model.InstanceIpv6Prefix;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterface;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterfaceSpecification;
import software.amazon.awssdk.services.ec2.model.InstancePrivateIpAddress;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;

import java.util.List;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The secondary private addresses, IPv6 addresses and prefixes a launch gives its primary interface. */
@QuarkusTest
class Ec2LaunchAddressesIntegrationTest {
    private static final String ACCOUNT = "555566668172";
    private static final Region REGION = Region.US_WEST_2;
    /** The addresses of the test's /25 subnet that AWS does not reserve. */
    private static final int ASSIGNABLE = 123;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ec2;
    private String subnet;
    /** The first four groups of the subnet's IPv6 block. */
    private String ipv6;

    @BeforeEach
    void network() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION);
        cleanup.register(ec2::close);
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.173.0.0/16").amazonProvidedIpv6CidrBlock(true))
                .vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(request -> request.vpcId(vpc)));
        String vpcBlock = ec2.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock();
        String block = IpamCidrs.firstFreeBlock(List.of(vpcBlock), List.of(IpamCidrs.firstBlock(vpcBlock, 64)), 64);
        ipv6 = block.substring(0, block.indexOf("::/64"));
        subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.173.0.0/25").ipv6CidrBlock(block))
                .subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(request -> request.subnetId(subnet)));
    }

    @Test
    void namedAddressesGoToTheInterfaceTheLaunchCreates() {
        Instance launched = launch(1, specification -> specification
                .privateIpAddresses(address -> address.privateIpAddress("10.173.0.21"),
                        address -> address.privateIpAddress("10.173.0.20").primary(true),
                        address -> address.privateIpAddress("10.173.0.22"))
                .ipv6Addresses(address -> address.ipv6Address(ipv6 + "::20"),
                        address -> address.ipv6Address(ipv6 + "::21"))).getFirst();

        InstanceNetworkInterface held = described(launched).networkInterfaces().getFirst();
        assertEquals("10.173.0.20", held.privateIpAddress());
        assertEquals(List.of("10.173.0.20", "10.173.0.21", "10.173.0.22"), ipv4(held));
        assertEquals(List.of(ipv6 + "::20", ipv6 + "::21"), ipv6(held));
        assertEquals(3, ec2.describeNetworkInterfaces(request -> request
                .networkInterfaceIds(held.networkInterfaceId())).networkInterfaces().getFirst().privateIpAddresses()
                .size());
        assertEquals(ASSIGNABLE - 3, available());

        ec2.terminateInstances(request -> request.instanceIds(launched.instanceId()));
        assertEquals(ASSIGNABLE, available());
        assertTrue(interfaces().isEmpty());
    }

    @Test
    void eachInstanceOfALaunchGetsItsOwn() {
        List<InstanceNetworkInterface> held = launch(2, specification -> specification
                .secondaryPrivateIpAddressCount(2).ipv6AddressCount(1)).stream()
                .map(launched -> described(launched).networkInterfaces().getFirst()).toList();
        assertEquals(6, held.stream().flatMap(each -> ipv4(each).stream()).distinct().count());
        assertEquals(List.of(3, 3), held.stream().map(each -> ipv4(each).size()).toList());
        assertEquals(2, held.stream().flatMap(each -> ipv6(each).stream()).distinct().count());

        List<InstanceNetworkInterface> prefixed = launch(2, specification -> specification.ipv4PrefixCount(2)
                .ipv6PrefixCount(1)).stream().map(launched -> described(launched).networkInterfaces().getFirst())
                .toList();
        assertEquals(4, prefixed.stream().flatMap(each -> each.ipv4Prefixes().stream())
                .map(InstanceIpv4Prefix::ipv4Prefix).distinct().count());
        assertEquals(List.of(2, 2), prefixed.stream().map(each -> each.ipv4Prefixes().size()).toList());
        assertEquals(List.of(ipv6 + ":1::/80", ipv6 + ":2::/80"), prefixed.stream()
                .flatMap(each -> each.ipv6Prefixes().stream()).map(InstanceIpv6Prefix::ipv6Prefix).toList());
        assertEquals(ASSIGNABLE - 6 - 2 - 4 * 16, available());
    }

    @Test
    void aLaunchThatCannotHaveItsAddressesLeavesNothing() {
        String taken = ec2.createNetworkInterface(request -> request.subnetId(subnet).privateIpAddress("10.173.0.21")
                .ipv6Addresses(address -> address.ipv6Address(ipv6 + "::21"))).networkInterface().networkInterfaceId();
        cleanup.register(() -> ec2.deleteNetworkInterface(request -> request.networkInterfaceId(taken)));

        refused("InvalidIPAddress.InUse", 1, specification -> specification
                .privateIpAddresses(address -> address.privateIpAddress("10.173.0.21")));
        refused("InvalidIPAddress.InUse", 1, specification -> specification
                .ipv6Addresses(address -> address.ipv6Address(ipv6 + "::21")));
        refused("InvalidIPAddress.InUse", 1, specification -> specification
                .ipv4Prefixes(prefix -> prefix.ipv4Prefix("10.173.0.16/28")));
        refused("InvalidParameterValue", 1, specification -> specification
                .privateIpAddresses(address -> address.privateIpAddress("10.174.0.21")));
        // A t3.small interface holds four addresses of a family.
        refused("PrivateIpAddressLimitExceeded", 1, specification -> specification.secondaryPrivateIpAddressCount(4));
        refused("InvalidParameterValue", 1, specification -> specification.ipv6AddressCount(5));
        // Three blocks of the subnet's eight are never free: its first, its last and the interface's.
        refused("InsufficientCidrBlocks", 2, specification -> specification.ipv4PrefixCount(3));

        assertEquals(List.of(taken), interfaces());
        assertEquals(ASSIGNABLE - 1, available());
        assertTrue(ec2.describeInstances().reservations().stream().flatMap(each -> each.instances().stream())
                .noneMatch(instance -> subnet.equals(instance.subnetId())));
    }

    @Test
    void combinationsThatAwsRefusesAreRefused() {
        String existing = ec2.createNetworkInterface(request -> request.subnetId(subnet)).networkInterface()
                .networkInterfaceId();
        cleanup.register(() -> ec2.deleteNetworkInterface(request -> request.networkInterfaceId(existing)));

        for (Consumer<InstanceNetworkInterfaceSpecification.Builder> named : List
                .<Consumer<InstanceNetworkInterfaceSpecification.Builder>>of(
                        specification -> specification.privateIpAddresses(
                                address -> address.privateIpAddress("10.173.0.21")),
                        specification -> specification.ipv6Addresses(address -> address.ipv6Address(ipv6 + "::21")),
                        specification -> specification.ipv4Prefixes(prefix -> prefix.ipv4Prefix("10.173.0.16/28")),
                        specification -> specification.ipv6Prefixes(prefix -> prefix.ipv6Prefix(ipv6 + ":1::/80")))) {
            refused("InvalidParameterCombination", 2, named);
        }
        refused("InvalidParameterCombination", 1, specification -> specification.secondaryPrivateIpAddressCount(1)
                .privateIpAddresses(address -> address.privateIpAddress("10.173.0.21")));
        refused("InvalidParameterCombination", 1,
                specification -> specification.secondaryPrivateIpAddressCount(1).ipv4PrefixCount(1));
        refused("InvalidParameterCombination", 1,
                specification -> specification.ipv6AddressCount(1).ipv6PrefixCount(1));
        refused("InvalidParameterCombination", 1, specification -> specification.subnetId(null)
                .networkInterfaceId(existing).secondaryPrivateIpAddressCount(1));
        assertAwsError("InvalidParameterCombination", 400, () -> run(request -> request.ipv6AddressCount(1)
                .networkInterfaces(specification -> specification.deviceIndex(0).subnetId(subnet))));
        assertEquals(List.of(existing), interfaces());
    }

    @Test
    void theRequestsOwnIpv6MembersReplaceTheSubnetsAutomaticAddress() {
        ec2.modifySubnetAttribute(request -> request.subnetId(subnet)
                .assignIpv6AddressOnCreation(value -> value.value(true)));

        assertEquals(1, ipv6(run(request -> request.subnetId(subnet)).getFirst()).size());
        assertEquals(2, ipv6(run(request -> request.subnetId(subnet).ipv6AddressCount(2)).getFirst()).size());
        assertEquals(List.of(), ipv6(run(request -> request.subnetId(subnet).ipv6AddressCount(0)).getFirst()));
        assertEquals(List.of(ipv6 + "::30"), ipv6(run(request -> request.subnetId(subnet)
                .ipv6Addresses(InstanceIpv6Address.builder().ipv6Address(ipv6 + "::30").build())).getFirst()));
    }

    @Test
    void theNumbersOfALaunchTemplateApply() {
        String template = ec2.createLaunchTemplate(request -> request.launchTemplateName("launch-addresses")
                .launchTemplateData(data -> data.imageId("ami-amazonlinux2023").instanceType(InstanceType.T3_SMALL)
                        .networkInterfaces(specification -> specification.deviceIndex(0).subnetId(subnet)
                                .secondaryPrivateIpAddressCount(2).ipv6AddressCount(1)))).launchTemplate()
                .launchTemplateId();
        cleanup.register(() -> ec2.deleteLaunchTemplate(request -> request.launchTemplateId(template)));

        InstanceNetworkInterface taken = run(request -> request.imageId(null).instanceType((InstanceType) null)
                .launchTemplate(launch -> launch.launchTemplateId(template))).getFirst();
        assertEquals(3, ipv4(taken).size());
        assertEquals(1, ipv6(taken).size());
        InstanceNetworkInterface replaced = run(request -> request.launchTemplate(launch -> launch
                .launchTemplateId(template)).networkInterfaces(specification -> specification.deviceIndex(0)
                .subnetId(subnet).secondaryPrivateIpAddressCount(1))).getFirst();
        assertEquals(2, ipv4(replaced).size());
        assertEquals(List.of(), ipv6(replaced));
    }

    @Test
    void theAddressesALaunchTemplateNamesApply() {
        String template = ec2.createLaunchTemplate(request -> request.launchTemplateName("launch-named-addresses")
                .launchTemplateData(data -> data.imageId("ami-amazonlinux2023").instanceType(InstanceType.T3_SMALL)
                        .networkInterfaces(specification -> specification.deviceIndex(0).subnetId(subnet)
                                .privateIpAddresses(address -> address.privateIpAddress("10.173.0.21").primary(false),
                                        address -> address.privateIpAddress("10.173.0.20").primary(true))
                                .ipv6Prefixes(prefix -> prefix.ipv6Prefix(ipv6 + ":1::/80"))))).launchTemplate()
                .launchTemplateId();
        cleanup.register(() -> ec2.deleteLaunchTemplate(request -> request.launchTemplateId(template)));

        assertAwsError("InvalidParameterCombination", 400, () -> run(request -> request.minCount(2).maxCount(2)
                .launchTemplate(launch -> launch.launchTemplateId(template))));
        InstanceNetworkInterface taken = run(request -> request.launchTemplate(launch -> launch
                .launchTemplateId(template))).getFirst();
        assertEquals("10.173.0.20", taken.privateIpAddress());
        assertEquals(List.of("10.173.0.20", "10.173.0.21"), ipv4(taken));
        assertEquals(List.of(ipv6 + ":1::/80"), taken.ipv6Prefixes().stream().map(InstanceIpv6Prefix::ipv6Prefix)
                .toList());
    }

    @Test
    void aFleetsInstancesGetTheirTemplatesAddresses() {
        String template = ec2.createLaunchTemplate(request -> request.launchTemplateName("fleet-addresses")
                .launchTemplateData(data -> data.imageId("ami-amazonlinux2023").instanceType(InstanceType.T3_SMALL)
                        .networkInterfaces(specification -> specification.deviceIndex(0).subnetId(subnet)
                                .secondaryPrivateIpAddressCount(1).ipv6PrefixCount(1)))).launchTemplate()
                .launchTemplateId();
        cleanup.register(() -> ec2.deleteLaunchTemplate(request -> request.launchTemplateId(template)));

        List<String> launched = ec2.createFleet(request -> request.type(FleetType.INSTANT)
                .targetCapacitySpecification(capacity -> capacity.totalTargetCapacity(2)
                        .defaultTargetCapacityType(DefaultTargetCapacityType.ON_DEMAND))
                .launchTemplateConfigs(config -> config.launchTemplateSpecification(specification -> specification
                        .launchTemplateId(template).version("1")))).instances().stream()
                .flatMap(each -> each.instanceIds().stream()).toList();
        cleanup.register(() -> ec2.terminateInstances(request -> request.instanceIds(launched)));
        List<InstanceNetworkInterface> held = ec2.describeInstances(request -> request.instanceIds(launched))
                .reservations().stream().flatMap(each -> each.instances().stream())
                .map(instance -> instance.networkInterfaces().getFirst()).toList();
        assertEquals(List.of(2, 2), held.stream().map(each -> ipv4(each).size()).toList());
        assertEquals(2, held.stream().flatMap(each -> each.ipv6Prefixes().stream())
                .map(InstanceIpv6Prefix::ipv6Prefix).distinct().count());
    }

    private void refused(String code, int count, Consumer<InstanceNetworkInterfaceSpecification.Builder> primary) {
        assertAwsError(code, 400, () -> launch(count, primary));
    }

    private List<Instance> launch(int count, Consumer<InstanceNetworkInterfaceSpecification.Builder> primary) {
        return launched(request -> request.minCount(count).maxCount(count).networkInterfaces(
                specification -> primary.accept(specification.deviceIndex(0).subnetId(subnet))));
    }

    /** Launches one instance; its interfaces as DescribeInstances shows them. */
    private List<InstanceNetworkInterface> run(Consumer<RunInstancesRequest.Builder> extra) {
        return described(launched(extra).getFirst()).networkInterfaces();
    }

    private List<Instance> launched(Consumer<RunInstancesRequest.Builder> extra) {
        List<Instance> launched = ec2.runInstances(request -> extra.accept(request.imageId("ami-amazonlinux2023")
                .instanceType(InstanceType.T3_SMALL).minCount(1).maxCount(1))).instances();
        cleanup.register(() -> ec2.terminateInstances(request -> request
                .instanceIds(launched.stream().map(Instance::instanceId).toList())));
        return launched;
    }

    private Instance described(Instance launched) {
        return ec2.describeInstances(request -> request.instanceIds(launched.instanceId())).reservations().getFirst()
                .instances().getFirst();
    }

    private int available() {
        return ec2.describeSubnets(request -> request.subnetIds(subnet)).subnets().getFirst()
                .availableIpAddressCount();
    }

    private List<String> interfaces() {
        return ec2.describeNetworkInterfaces(request -> request.filters(Filter.builder().name("subnet-id")
                .values(subnet).build())).networkInterfaces().stream().map(each -> each.networkInterfaceId()).toList();
    }

    private static List<String> ipv4(InstanceNetworkInterface held) {
        return held.privateIpAddresses().stream().map(InstancePrivateIpAddress::privateIpAddress).toList();
    }

    private static List<String> ipv6(InstanceNetworkInterface held) {
        return held.ipv6Addresses().stream().map(InstanceIpv6Address::ipv6Address).toList();
    }
}
