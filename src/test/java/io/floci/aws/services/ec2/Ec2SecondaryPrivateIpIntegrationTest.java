package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Address;
import software.amazon.awssdk.services.ec2.model.AssignPrivateIpAddressesRequest;
import software.amazon.awssdk.services.ec2.model.AssignedPrivateIpAddress;
import software.amazon.awssdk.services.ec2.model.CreateNetworkInterfaceRequest;
import software.amazon.awssdk.services.ec2.model.DomainType;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstancePrivateIpAddress;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ec2.model.NetworkInterfacePrivateIpAddress;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Secondary private IPv4 addresses given to and taken from network interfaces. */
@QuarkusTest
class Ec2SecondaryPrivateIpIntegrationTest {
    private static final String ACCOUNT = "555566668170";
    private static final Region REGION = Region.US_WEST_2;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    Ec2Service service;

    private Ec2Client ec2;
    private String subnet;

    @Test
    void anInterfaceGetsAndGivesBackSecondaryAddresses() {
        network("10.171.0.0/28");
        String eni = create(request -> request.privateIpAddress("10.171.0.4"));

        assertEquals(List.of("10.171.0.9", "10.171.0.10"),
                assign(eni, request -> request.privateIpAddresses("10.171.0.9", "10.171.0.10", "10.171.0.9")));
        assertEquals(List.of(), assign(eni, request -> request.privateIpAddresses("10.171.0.4", "10.171.0.9")));
        List<String> counted = assign(eni, request -> request.secondaryPrivateIpAddressCount(2));

        NetworkInterface described = describe(eni);
        assertEquals("10.171.0.4", described.privateIpAddress());
        assertEquals(List.of("10.171.0.4", "10.171.0.9", "10.171.0.10", counted.getFirst(), counted.getLast()),
                addresses(described));
        assertEquals(List.of(true, false, false, false, false),
                described.privateIpAddresses().stream().map(NetworkInterfacePrivateIpAddress::primary).toList());
        assertEquals("ip-10-171-0-9.us-west-2.compute.internal",
                described.privateIpAddresses().get(1).privateDnsName());

        unassign(eni, "10.171.0.9", counted.getFirst());
        assertEquals(List.of("10.171.0.4", "10.171.0.10", counted.getLast()), addresses(describe(eni)));
        String other = create(request -> request.privateIpAddress("10.171.0.9"));
        assertEquals("10.171.0.9", describe(other).privateIpAddress());
    }

    @Test
    void aRequestThatCannotBeMetInFullChangesNothing() {
        network("10.171.0.0/28");
        String eni = create(request -> request.privateIpAddress("10.171.0.4"));
        create(request -> request.privateIpAddress("10.171.0.5"));

        refused("InvalidParameterValue", eni, request -> request.privateIpAddresses("10.171.0.6", "10.171.0.5"));
        refused("InvalidParameterValue", eni, request -> request.privateIpAddresses("10.171.0.6", "10.172.0.6"));
        refused("InvalidParameterValue", eni, request -> request.privateIpAddresses("10.171.0.3"));
        refused("InsufficientFreeAddressesInSubnet", eni, request -> request.secondaryPrivateIpAddressCount(10));
        refused("PrivateIpAddressLimitExceeded", eni, request -> request.secondaryPrivateIpAddressCount(1000));
        refused("MissingParameter", eni, request -> { });
        refused("InvalidParameterCombination", eni,
                request -> request.privateIpAddresses("10.171.0.6").secondaryPrivateIpAddressCount(1));
        refused("InvalidParameterValue", eni, request -> request.secondaryPrivateIpAddressCount(-1));
        refused("InvalidNetworkInterfaceID.NotFound", "eni-0123456789abcdef0",
                request -> request.secondaryPrivateIpAddressCount(1));
        assertEquals(List.of("10.171.0.4"), addresses(describe(eni)));
        // Eleven addresses are assignable and two are held.
        assertEquals(9, assign(eni, request -> request.secondaryPrivateIpAddressCount(9)).size());
    }

    @Test
    void onlySecondaryAddressesOfTheInterfaceAreTaken() {
        network("10.171.0.0/28");
        String eni = create(request -> request.privateIpAddress("10.171.0.4"));
        assign(eni, request -> request.privateIpAddresses("10.171.0.6"));

        assertAwsError("InvalidParameterValue", 400, () -> unassign(eni, "10.171.0.4"));
        assertAwsError("InvalidParameterValue", 400, () -> unassign(eni, "10.171.0.6", "10.171.0.7"));
        assertAwsError("MissingParameter", 400, () -> unassign(eni));
        assertEquals(List.of("10.171.0.4", "10.171.0.6"), addresses(describe(eni)));
    }

    @Test
    void anAddressOfAnotherInterfaceMovesOnlyWhenTheRequestAllowsIt() {
        network("10.171.0.0/24");
        String from = create(request -> request.privateIpAddress("10.171.0.20"));
        String to = create(request -> request.privateIpAddress("10.171.0.30"));
        assign(from, request -> request.privateIpAddresses("10.171.0.21", "10.171.0.22"));
        Address elasticIp = elasticIp(from, "10.171.0.21");

        refused("InvalidParameterValue", to, request -> request.privateIpAddresses("10.171.0.21"));
        refused("InvalidParameterValue", to,
                request -> request.privateIpAddresses("10.171.0.21", "10.171.0.20").allowReassignment(true));
        assertEquals(List.of("10.171.0.20", "10.171.0.21", "10.171.0.22"), addresses(describe(from)));

        assertEquals(List.of("10.171.0.21"), assign(to,
                request -> request.privateIpAddresses("10.171.0.21").allowReassignment(true)));

        assertEquals(List.of("10.171.0.20", "10.171.0.22"), addresses(describe(from)));
        NetworkInterface holder = describe(to);
        assertEquals(List.of("10.171.0.30", "10.171.0.21"), addresses(holder));
        assertNull(holder.privateIpAddresses().getFirst().association());
        assertEquals(elasticIp.publicIp(), holder.privateIpAddresses().getLast().association().publicIp());
        Address moved = address(elasticIp);
        assertEquals(to, moved.networkInterfaceId());
        assertEquals("10.171.0.21", moved.privateIpAddress());
        assertEquals(elasticIp.associationId(), moved.associationId());
    }

    @Test
    void anElasticIpLeavesWithTheAddressItIsOn() {
        network("10.171.0.0/24");
        String eni = create(request -> request.privateIpAddress("10.171.0.20"));
        assign(eni, request -> request.privateIpAddresses("10.171.0.21", "10.171.0.22"));
        Address onPrimary = elasticIp(eni, "10.171.0.20");
        Address leaving = elasticIp(eni, "10.171.0.21");

        unassign(eni, "10.171.0.21");

        assertNull(address(leaving).associationId());
        assertNull(address(leaving).networkInterfaceId());
        assertEquals(onPrimary.associationId(), address(onPrimary).associationId());
        assertEquals(List.of("10.171.0.20", "10.171.0.22"), addresses(describe(eni)));
        assertEquals(onPrimary.publicIp(), describe(eni).association().publicIp());
    }

    @Test
    void theInterfaceOfAnInstanceHoldsAsManyAddressesAsItsTypeAllows() {
        network("10.171.0.0/28");
        Instance launched = launch();
        String eni = launched.networkInterfaces().getFirst().networkInterfaceId();
        String primary = launched.privateIpAddress();
        Address elasticIp = elasticIp(eni, primary);

        String secondary = assign(eni, request -> request.secondaryPrivateIpAddressCount(1)).getFirst();
        refused("PrivateIpAddressLimitExceeded", eni, request -> request.secondaryPrivateIpAddressCount(1));

        NetworkInterface described = describe(eni);
        assertEquals(List.of(primary, secondary), addresses(described));
        assertEquals(launched.instanceId(), described.attachment().instanceId());
        assertTrue(described.attachment().deleteOnTermination());
        assertEquals(elasticIp.publicIp(), described.association().publicIp());
        Instance instance = instance(launched.instanceId());
        assertEquals(primary, instance.privateIpAddress());
        assertEquals(elasticIp.publicIp(), instance.publicIpAddress());
        List<InstancePrivateIpAddress> held = instance.networkInterfaces().getFirst().privateIpAddresses();
        assertEquals(List.of(primary, secondary),
                held.stream().map(InstancePrivateIpAddress::privateIpAddress).toList());
        assertEquals(List.of(true, false), held.stream().map(InstancePrivateIpAddress::primary).toList());
        Map<String, String> metadata = service.networkMetadata(
                service.findInstanceForAccount(ACCOUNT, REGION.id(), launched.instanceId()).orElseThrow())
                .get(described.macAddress());
        assertEquals(primary + "\n" + secondary, metadata.get("local-ipv4s"));

        ec2.terminateInstances(request -> request.instanceIds(launched.instanceId()));
        assertAwsError("InvalidNetworkInterfaceID.NotFound", 400, () -> describe(eni));
        assertNull(address(elasticIp).associationId());
        String other = create(request -> request.privateIpAddress(secondary));
        assertEquals(secondary, describe(other).privateIpAddress());
    }

    @Test
    void aSecondaryAddressOfAnInstanceTakesAnElasticIpOfItsOwn() {
        network("10.171.0.0/24");
        Instance launched = launch();
        String eni = launched.networkInterfaces().getFirst().networkInterfaceId();
        String secondary = assign(eni, request -> request.secondaryPrivateIpAddressCount(1)).getFirst();

        Address elasticIp = elasticIp(eni, secondary);

        InstancePrivateIpAddress held = instance(launched.instanceId()).networkInterfaces().getFirst()
                .privateIpAddresses().getLast();
        assertEquals(secondary, held.privateIpAddress());
        assertEquals(elasticIp.publicIp(), held.association().publicIp());
        unassign(eni, secondary);
        assertNull(address(elasticIp).associationId());
        assertEquals(List.of(launched.privateIpAddress()), addresses(describe(eni)));
    }

    private void refused(String code, String eni, Consumer<AssignPrivateIpAddressesRequest.Builder> request) {
        assertAwsError(code, 400, () -> assign(eni, request));
    }

    private List<String> assign(String eni, Consumer<AssignPrivateIpAddressesRequest.Builder> extra) {
        return ec2.assignPrivateIpAddresses(request -> {
            request.networkInterfaceId(eni);
            extra.accept(request);
        }).assignedPrivateIpAddresses().stream().map(AssignedPrivateIpAddress::privateIpAddress).toList();
    }

    private void unassign(String eni, String... addresses) {
        ec2.unassignPrivateIpAddresses(request -> request.networkInterfaceId(eni).privateIpAddresses(addresses));
    }

    private void network(String subnetBlock) {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION);
        cleanup.register(ec2::close);
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.171.0.0/16")).vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(request -> request.vpcId(vpc)));
        subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock(subnetBlock)).subnet().subnetId();
        String made = subnet;
        cleanup.register(() -> ec2.deleteSubnet(request -> request.subnetId(made)));
    }

    private String create(Consumer<CreateNetworkInterfaceRequest.Builder> extra) {
        String eni = ec2.createNetworkInterface(request -> {
            request.subnetId(subnet);
            extra.accept(request);
        }).networkInterface().networkInterfaceId();
        cleanup.register(() -> ec2.deleteNetworkInterface(request -> request.networkInterfaceId(eni)));
        return eni;
    }

    private Instance launch() {
        // A t2.micro interface holds two private addresses.
        Instance instance = ec2.runInstances(request -> request.imageId("ami-amazonlinux2023")
                .instanceType("t2.micro").minCount(1).maxCount(1).subnetId(subnet)).instances().getFirst();
        cleanup.register(() -> ec2.terminateInstances(request -> request.instanceIds(instance.instanceId())));
        return instance;
    }

    private Address elasticIp(String eni, String privateIp) {
        String allocation = ec2.allocateAddress(request -> request.domain(DomainType.VPC)).allocationId();
        cleanup.register(() -> ec2.releaseAddress(request -> request.allocationId(allocation)));
        ec2.associateAddress(request -> request.allocationId(allocation).networkInterfaceId(eni)
                .privateIpAddress(privateIp));
        Address address = ec2.describeAddresses(request -> request.allocationIds(allocation)).addresses().getFirst();
        cleanup.register(() -> {
            String association = address(address).associationId();
            if (association != null) {
                ec2.disassociateAddress(request -> request.associationId(association));
            }
        });
        return address;
    }

    private Address address(Address address) {
        return ec2.describeAddresses(request -> request.allocationIds(address.allocationId())).addresses().getFirst();
    }

    private Instance instance(String id) {
        return ec2.describeInstances(request -> request.instanceIds(id)).reservations().getFirst()
                .instances().getFirst();
    }

    private NetworkInterface describe(String eni) {
        return ec2.describeNetworkInterfaces(request -> request.networkInterfaceIds(eni)).networkInterfaces()
                .getFirst();
    }

    private static List<String> addresses(NetworkInterface ni) {
        return ni.privateIpAddresses().stream().map(NetworkInterfacePrivateIpAddress::privateIpAddress).toList();
    }
}
