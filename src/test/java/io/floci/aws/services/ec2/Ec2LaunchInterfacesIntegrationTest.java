package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Address;
import software.amazon.awssdk.services.ec2.model.AllocateAddressResponse;
import software.amazon.awssdk.services.ec2.model.AttachNetworkInterfaceResponse;
import software.amazon.awssdk.services.ec2.model.DefaultTargetCapacityType;
import software.amazon.awssdk.services.ec2.model.FleetType;
import software.amazon.awssdk.services.ec2.model.GroupIdentifier;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterface;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterfaceSpecification;
import software.amazon.awssdk.services.ec2.model.InstanceStateName;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ec2.model.NetworkInterfaceStatus;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The network interfaces a launch gives its instances beside their primary one. */
@QuarkusTest
class Ec2LaunchInterfacesIntegrationTest {
    private static final String ACCOUNT = "555566668178";
    private static final Region REGION = Region.US_WEST_2;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    Ec2Service service;

    private Ec2Client ec2;
    private String vpc;
    private String front;
    private String back;
    private String frontGroup;
    private String backGroup;

    @BeforeEach
    void network() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION);
        cleanup.register(ec2::close);
        vpc = ec2.createVpc(request -> request.cidrBlock("10.178.0.0/16")).vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(request -> request.vpcId(vpc)));
        front = subnet("10.178.0.0/24", "us-west-2a");
        back = subnet("10.178.1.0/24", "us-west-2a");
        frontGroup = group("front");
        backGroup = group("back");
    }

    @Test
    void eachInterfaceIsMadeAsItsSpecificationSays() {
        // The primary interface is the one of device index 0, wherever the request lists it.
        Instance launched = launch(1, second -> second.deviceIndex(1).subnetId(back).groups(backGroup)
                        .description("back").privateIpAddress("10.178.1.20").secondaryPrivateIpAddressCount(1),
                primary -> primary.deviceIndex(0).subnetId(front).groups(frontGroup).privateIpAddress("10.178.0.20"),
                third -> third.deviceIndex(2).deleteOnTermination(false)).getFirst();
        assertEquals("10.178.0.20", launched.privateIpAddress());
        assertEquals(front, launched.subnetId());

        List<InstanceNetworkInterface> held = interfacesOf(launched.instanceId());
        assertEquals(List.of(front, back, front), held.stream().map(InstanceNetworkInterface::subnetId).toList());
        assertEquals(List.of("10.178.0.20", "10.178.1.20"),
                held.stream().limit(2).map(InstanceNetworkInterface::privateIpAddress).toList());
        assertEquals(List.of(1, 2, 1), held.stream().map(each -> each.privateIpAddresses().size()).toList());
        assertEquals(List.of(true, true, false),
                held.stream().map(each -> each.attachment().deleteOnTermination()).toList());
        assertEquals(List.of(0, 0, 0), held.stream().map(each -> each.attachment().networkCardIndex()).toList());
        assertEquals(List.of(frontGroup, backGroup),
                held.stream().limit(2).map(each -> each.groups().getFirst().groupId()).toList());
        // One that gives no group has the default group of its VPC, not the primary's.
        assertEquals(List.of("default"), held.get(2).groups().stream().map(GroupIdentifier::groupName).toList());
        assertEquals(List.of(frontGroup), described(launched.instanceId()).securityGroups().stream()
                .map(GroupIdentifier::groupId).toList());

        NetworkInterface second = networkInterface(held.get(1).networkInterfaceId());
        assertEquals("back", second.description());
        assertEquals(NetworkInterfaceStatus.IN_USE, second.status());
        assertEquals(launched.instanceId(), second.attachment().instanceId());
        assertEquals(1, second.attachment().deviceIndex());

        String kept = held.get(2).networkInterfaceId();
        cleanup.register(() -> ec2.deleteNetworkInterface(request -> request.networkInterfaceId(kept)));
        ec2.terminateInstances(request -> request.instanceIds(launched.instanceId()));
        assertEquals(List.of(kept), interfaces());
        assertEquals(NetworkInterfaceStatus.AVAILABLE, networkInterface(kept).status());
    }

    @Test
    void anExistingInterfaceIsAttachedAndStays() {
        String existing = existing(back, backGroup);
        Instance launched = launch(1, primary -> primary.deviceIndex(0).subnetId(front),
                second -> second.deviceIndex(1).networkInterfaceId(existing)).getFirst();
        InstanceNetworkInterface held = interfacesOf(launched.instanceId()).get(1);
        assertEquals(existing, held.networkInterfaceId());
        assertEquals(List.of(backGroup), held.groups().stream().map(GroupIdentifier::groupId).toList());
        assertFalse(held.attachment().deleteOnTermination());
        assertAwsError("InvalidNetworkInterface.InUse", 400, () -> launch(1,
                primary -> primary.deviceIndex(0).subnetId(front),
                second -> second.deviceIndex(1).networkInterfaceId(existing)));

        ec2.terminateInstances(request -> request.instanceIds(launched.instanceId()));
        assertEquals(List.of(existing), interfaces());
        assertEquals(NetworkInterfaceStatus.AVAILABLE, networkInterface(existing).status());
    }

    /** A launch that fails ends its instance before it gives the interfaces back, and a read may come between. */
    @Test
    void interfacesOfAnInstanceThatEndedGoWithItWhateverReadsThemFirst() {
        String existing = existing(back, backGroup);
        String launched = launch(1, primary -> primary.deviceIndex(0).subnetId(front),
                second -> second.deviceIndex(1).subnetId(back).groups(backGroup),
                third -> third.deviceIndex(2).networkInterfaceId(existing)).getFirst().instanceId();
        String second = interfacesOf(launched).get(1).networkInterfaceId();
        ec2.assignPrivateIpAddresses(request -> request.networkInterfaceId(second).secondaryPrivateIpAddressCount(1));
        service.findInstanceForAccount(ACCOUNT, REGION.id(), launched).orElseThrow()
                .setState(InstanceState.terminated());

        assertAwsError("InvalidNetworkInterfaceID.NotFound", 400, () -> ec2.assignPrivateIpAddresses(request ->
                request.networkInterfaceId(second).secondaryPrivateIpAddressCount(1)));
        assertEquals(List.of(existing), interfaces());
        assertEquals(NetworkInterfaceStatus.AVAILABLE, networkInterface(existing).status());
    }

    @Test
    void eachInstanceOfALaunchGetsItsOwnInterfaces() {
        List<Instance> launched = launch(2, primary -> primary.deviceIndex(0).subnetId(front),
                second -> second.deviceIndex(1).subnetId(back));
        assertEquals(List.of(front, back, front, back), launched.stream().flatMap(each ->
                interfacesOf(each.instanceId()).stream()).map(InstanceNetworkInterface::subnetId).toList());
        assertEquals(4, interfaces().size());
    }

    @Test
    void severalInterfacesGetNoAutomaticPublicAddress() {
        ec2.modifySubnetAttribute(request -> request.subnetId(front).mapPublicIpOnLaunch(value -> value.value(true)));
        assertNull(described(launch(1, primary -> primary.deviceIndex(0).subnetId(front),
                second -> second.deviceIndex(1).subnetId(back)).getFirst().instanceId()).publicIpAddress());
        refused("InvalidParameterCombination", primary -> primary.deviceIndex(0).subnetId(front)
                .associatePublicIpAddress(true), second -> second.deviceIndex(1).subnetId(back));
        refused("InvalidParameterCombination", primary -> primary.deviceIndex(0).subnetId(front),
                second -> second.deviceIndex(1).subnetId(back).associatePublicIpAddress(true));
    }

    @Test
    void anElasticIpOfTheInstanceIsOnItsPrimaryInterface() {
        String launched = launch(1, primary -> primary.deviceIndex(0).subnetId(front),
                second -> second.deviceIndex(1).subnetId(back)).getFirst().instanceId();
        String primary = interfacesOf(launched).getFirst().networkInterfaceId();
        AllocateAddressResponse address = elasticIp();
        ec2.associateAddress(request -> request.allocationId(address.allocationId()).networkInterfaceId(primary));

        assertEquals(address.publicIp(), networkInterface(primary).association().publicIp());
        assertNull(networkInterface(interfacesOf(launched).get(1).networkInterfaceId()).association());
    }

    @Test
    void anInterfaceBesideThePrimaryOneTakesElasticIps() {
        String launched = launch(1, primary -> primary.deviceIndex(0).subnetId(front),
                second -> second.deviceIndex(1).subnetId(back).privateIpAddress("10.178.1.20")
                        .secondaryPrivateIpAddressCount(1),
                third -> third.deviceIndex(2).subnetId(back)).getFirst().instanceId();
        String second = interfacesOf(launched).get(1).networkInterfaceId();
        String third = interfacesOf(launched).get(2).networkInterfaceId();
        AllocateAddressResponse first = elasticIp();
        AllocateAddressResponse other = elasticIp();
        String association = associate(first, second, null);
        String secondary = interfacesOf(launched).get(1).privateIpAddresses().get(1).privateIpAddress();
        associate(other, second, secondary);

        Address held = address(first);
        assertEquals(association, held.associationId());
        assertEquals(List.of(launched, second, "10.178.1.20", first.publicIp()),
                List.of(held.instanceId(), held.networkInterfaceId(), held.privateIpAddress(), held.publicIp()));
        assertEquals(Set.of(first.allocationId(), other.allocationId()), ec2.describeAddresses(request -> request
                .filters(filter -> filter.name("instance-id").values(launched))).addresses().stream()
                .map(Address::allocationId).collect(Collectors.toSet()));
        InstanceNetworkInterface shown = interfacesOf(launched).get(1);
        assertEquals(first.publicIp(), shown.association().publicIp());
        assertTrue(shown.association().publicDnsName().contains(first.publicIp().replace('.', '-')));
        assertEquals(List.of(first.publicIp(), other.publicIp()), shown.privateIpAddresses().stream()
                .map(each -> each.association().publicIp()).toList());
        // The instance's own public address is that of its primary interface.
        assertNull(described(launched).publicIpAddress());
        assertNull(interfacesOf(launched).getFirst().association());
        assertEquals(launched, ec2.describeInstances(request -> request.filters(filter -> filter
                .name("network-interface.association.public-ip").values(first.publicIp()))).reservations().getFirst()
                .instances().getFirst().instanceId());

        // A private address has one Elastic IP, and an Elastic IP one private address.
        AllocateAddressResponse next = elasticIp();
        associate(next, second, null);
        assertNull(address(first).associationId());
        associate(other, third, null);
        assertEquals(third, address(other).networkInterfaceId());

        ec2.disassociateAddress(request -> request.associationId(address(next).associationId()));
        assertNull(interfacesOf(launched).get(1).association());
        ec2.terminateInstances(request -> request.instanceIds(launched));
        assertEquals(List.of(), interfaces());
        assertNull(address(other).associationId());
    }

    @Test
    void anElasticIpMovesWithTheSecondaryAddressItIsOn() {
        String single = existing(back, backGroup);
        ec2.assignPrivateIpAddresses(request -> request.networkInterfaceId(single).privateIpAddresses("10.178.1.30"));
        AllocateAddressResponse address = elasticIp();
        associate(address, single, "10.178.1.30");
        String launched = launch(1, primary -> primary.deviceIndex(0).subnetId(front),
                second -> second.deviceIndex(1).subnetId(back)).getFirst().instanceId();
        String second = interfacesOf(launched).get(1).networkInterfaceId();

        ec2.assignPrivateIpAddresses(request -> request.networkInterfaceId(second).privateIpAddresses("10.178.1.30")
                .allowReassignment(true));

        Address held = address(address);
        assertEquals(List.of(second, launched, "10.178.1.30"),
                List.of(held.networkInterfaceId(), held.instanceId(), held.privateIpAddress()));
        assertNull(described(launched).publicIpAddress());
    }

    /** "If the instance has more than one network interface, you must specify a network interface ID." */
    @Test
    void anInstanceIsNamedAloneOnlyWithOneInterface() {
        AllocateAddressResponse address = elasticIp();
        String several = launch(1, primary -> primary.deviceIndex(0).subnetId(front),
                second -> second.deviceIndex(1).subnetId(back)).getFirst().instanceId();
        assertAwsError("InvalidInstanceID", 400, () -> ec2.associateAddress(request -> request
                .allocationId(address.allocationId()).instanceId(several)));
        assertAwsError("InvalidInstanceID.NotFound", 400, () -> ec2.associateAddress(request -> request
                .allocationId(address.allocationId()).instanceId("i-0123456789abcdef0")));
        assertNull(address(address).associationId());

        String single = launch(1, primary -> primary.deviceIndex(0).subnetId(front)).getFirst().instanceId();
        ec2.associateAddress(request -> request.allocationId(address.allocationId()).instanceId(single));
        assertEquals(single, address(address).instanceId());
    }

    @Test
    void anElasticIpIsTakenFromAnotherResourceOnlyWhereTheRequestAllowsIt() {
        AllocateAddressResponse address = elasticIp();
        String single = launch(1, primary -> primary.deviceIndex(0).subnetId(front)).getFirst().instanceId();
        String existing = existing(back, backGroup);
        associate(address, existing, null);

        assertAwsError("Resource.AlreadyAssociated", 400, () -> ec2.associateAddress(request -> request
                .allocationId(address.allocationId()).instanceId(single).allowReassociation(false)));
        assertEquals(existing, address(address).networkInterfaceId());
        ec2.associateAddress(request -> request.allocationId(address.allocationId()).networkInterfaceId(existing)
                .allowReassociation(false));

        ec2.associateAddress(request -> request.allocationId(address.allocationId()).instanceId(single));
        assertAwsError("Resource.AlreadyAssociated", 400, () -> ec2.associateAddress(request -> request
                .allocationId(address.allocationId()).networkInterfaceId(existing).allowReassociation(false)));
        ec2.associateAddress(request -> request.allocationId(address.allocationId()).instanceId(single)
                .allowReassociation(false));
        assertEquals(single, address(address).instanceId());
    }

    @Test
    void anElasticIpIsReleasedOnlyInItsBorderGroup() {
        String allocation = ec2.allocateAddress().allocationId();
        assertAwsError("InvalidAddress.NotFound", 400, () -> ec2.releaseAddress(request -> request
                .allocationId(allocation).networkBorderGroup("us-west-2-lax-1")));
        ec2.releaseAddress(request -> request.allocationId(allocation).networkBorderGroup("us-west-2"));
        assertAwsError("InvalidAllocationID.NotFound", 400,
                () -> ec2.describeAddresses(request -> request.allocationIds(allocation)));
    }

    @Test
    void aLaunchThatCannotHaveItsInterfacesLeavesNothing() {
        String existing = existing(back, backGroup);
        String elsewhere = existing(subnet("10.178.2.0/24", "us-west-2b"), backGroup);
        List<String> before = interfaces();
        Consumer<InstanceNetworkInterfaceSpecification.Builder> primary =
                specification -> specification.deviceIndex(0).subnetId(front);

        refused("MissingParameter", primary, second -> second.subnetId(back));
        refused("InvalidParameterValue", primary, second -> second.deviceIndex(0).subnetId(back));
        refused("InvalidParameterValue", primary, second -> second.deviceIndex(1).networkCardIndex(1).subnetId(back));
        refused("InvalidSubnetID.NotFound", primary, second -> second.deviceIndex(1)
                .subnetId("subnet-0123456789abcdef0"));
        refused("InvalidGroup.NotFound", primary, second -> second.deviceIndex(1).subnetId(back)
                .groups("sg-0123456789abcdef0"));
        refused("PrivateIpAddressLimitExceeded", primary, second -> second.deviceIndex(1).subnetId(back)
                .secondaryPrivateIpAddressCount(4));
        refused("InvalidParameterCombination", primary, second -> second.deviceIndex(1)
                .networkInterfaceId(elsewhere));
        refused("InvalidParameterCombination", primary, second -> second.deviceIndex(1)
                .networkInterfaceId(existing).deleteOnTermination(true));
        refused("InvalidNetworkInterface.InUse", primary, second -> second.deviceIndex(1)
                .networkInterfaceId(existing), third -> third.deviceIndex(2).networkInterfaceId(existing));
        assertAwsError("InvalidParameterCombination", 400, () -> launch(2, primary,
                second -> second.deviceIndex(1).networkInterfaceId(existing)));
        // A t3.small has three interfaces.
        refused("AttachmentLimitExceeded", primary, second -> second.deviceIndex(1).subnetId(back),
                third -> third.deviceIndex(2).subnetId(back), fourth -> fourth.deviceIndex(3).subnetId(back));
        // Found only once the one before has the address: what the launch made already goes again.
        refused("InvalidIPAddress.InUse", primary, second -> second.deviceIndex(1).subnetId(back)
                        .privateIpAddress("10.178.1.30"),
                third -> third.deviceIndex(2).subnetId(back).privateIpAddress("10.178.1.30"));
        refused("InvalidIPAddress.InUse", specification -> specification.deviceIndex(0).subnetId(front)
                        .privateIpAddress("10.178.0.30"), second -> second.deviceIndex(1).networkInterfaceId(existing),
                third -> third.deviceIndex(2).subnetId(front).privateIpAddress("10.178.0.30"));

        assertEquals(before, interfaces());
        assertTrue(ec2.describeInstances(request -> request.filters(filter -> filter.name("vpc-id").values(vpc),
                filter -> filter.name("instance-state-name").values("pending", "running"))).reservations().isEmpty());
        assertEquals(NetworkInterfaceStatus.AVAILABLE, networkInterface(existing).status());
    }

    @Test
    void anAttachIsHeldToTheInstancesZoneAndType() {
        String instance = launch(1, primary -> primary.deviceIndex(0).subnetId(front),
                second -> second.deviceIndex(1).subnetId(back)).getFirst().instanceId();
        String elsewhere = existing(subnet("10.178.2.0/24", "us-west-2b"), backGroup);
        String third = existing(back, backGroup);
        String fourth = existing(back, backGroup);
        assertEquals(InstanceStateName.RUNNING, described(instance).state().name());
        assertAwsError("InvalidParameterCombination", 400, () -> attach(elsewhere, instance, 2, null));
        assertAwsError("InvalidParameterValue", 400, () -> attach(third, instance, 2, 1));
        assertAwsError("InvalidParameterValue", 400, () -> attach(third, instance, 1, 0));

        assertEquals(0, attach(third, instance, 2, 0).networkCardIndex());
        assertAwsError("AttachmentLimitExceeded", 400, () -> attach(fourth, instance, 3, null));
        assertEquals(NetworkInterfaceStatus.AVAILABLE, networkInterface(fourth).status());
        assertEquals(3, interfacesOf(instance).size());
    }

    private AttachNetworkInterfaceResponse attach(String networkInterface, String instance, int device, Integer card) {
        return ec2.attachNetworkInterface(request -> request.networkInterfaceId(networkInterface)
                .instanceId(instance).deviceIndex(device).networkCardIndex(card));
    }

    @Test
    void theInterfacesOfALaunchTemplateApplyUnlessTheRequestGivesItsOwn() {
        String existing = existing(back, backGroup);
        String template = ec2.createLaunchTemplate(request -> request.launchTemplateName("launch-interfaces")
                .launchTemplateData(data -> data.imageId("ami-amazonlinux2023").instanceType(InstanceType.T3_SMALL)
                        .networkInterfaces(second -> second.deviceIndex(1).subnetId(back).groups(backGroup),
                                third -> third.deviceIndex(2).networkInterfaceId(existing),
                                primary -> primary.deviceIndex(0).subnetId(front).groups(frontGroup))
                        .tagSpecifications(tags -> tags.resourceType(ResourceType.NETWORK_INTERFACE)
                                .tags(tag -> tag.key("team").value("blue"))))).launchTemplate().launchTemplateId();
        cleanup.register(() -> ec2.deleteLaunchTemplate(request -> request.launchTemplateId(template)));

        String launched = run(request -> request.launchTemplate(launch -> launch.launchTemplateId(template)))
                .getFirst().instanceId();
        List<InstanceNetworkInterface> held = interfacesOf(launched);
        assertEquals(List.of(front, back, back), held.stream().map(InstanceNetworkInterface::subnetId).toList());
        assertEquals(List.of(List.of(frontGroup), List.of(backGroup), List.of(backGroup)), held.stream()
                .map(each -> each.groups().stream().map(GroupIdentifier::groupId).toList()).toList());
        assertEquals(existing, held.get(2).networkInterfaceId());
        // The template's tags are for what the launch makes.
        assertEquals(List.of(1, 1, 0), held.stream().map(each -> networkInterface(each.networkInterfaceId()).tagSet()
                .size()).toList());

        assertEquals(1, interfacesOf(run(request -> request.launchTemplate(launch -> launch
                .launchTemplateId(template)).networkInterfaces(primary -> primary.deviceIndex(0).subnetId(front)))
                .getFirst().instanceId()).size());
        // A fleet launches on no interface that exists already.
        List<String> fleet = ec2.createFleet(request -> request.type(FleetType.INSTANT)
                .targetCapacitySpecification(capacity -> capacity.totalTargetCapacity(2)
                        .defaultTargetCapacityType(DefaultTargetCapacityType.ON_DEMAND))
                .launchTemplateConfigs(config -> config.launchTemplateSpecification(specification -> specification
                        .launchTemplateId(template).version("1")))).instances().stream()
                .flatMap(each -> each.instanceIds().stream()).toList();
        cleanup.register(() -> ec2.terminateInstances(request -> request.instanceIds(fleet)));
        assertEquals(List.of(front, back, front, back), fleet.stream().flatMap(each -> interfacesOf(each).stream())
                .map(InstanceNetworkInterface::subnetId).toList());
        assertEquals(List.of(frontGroup, backGroup, frontGroup, backGroup), fleet.stream()
                .flatMap(each -> interfacesOf(each).stream()).map(each -> each.groups().getFirst().groupId())
                .toList());
    }

    @SafeVarargs
    private void refused(String code, Consumer<InstanceNetworkInterfaceSpecification.Builder>... interfaces) {
        assertAwsError(code, 400, () -> launch(1, interfaces));
    }

    @SafeVarargs
    private List<Instance> launch(int count, Consumer<InstanceNetworkInterfaceSpecification.Builder>... interfaces) {
        return run(request -> request.minCount(count).maxCount(count).networkInterfaces(interfaces));
    }

    private List<Instance> run(Consumer<RunInstancesRequest.Builder> extra) {
        List<Instance> launched = ec2.runInstances(request -> extra.accept(request.imageId("ami-amazonlinux2023")
                .instanceType(InstanceType.T3_SMALL).minCount(1).maxCount(1))).instances();
        cleanup.register(() -> ec2.terminateInstances(request -> request
                .instanceIds(launched.stream().map(Instance::instanceId).toList())));
        return launched;
    }

    private Instance described(String instance) {
        return ec2.describeInstances(request -> request.instanceIds(instance)).reservations().getFirst().instances()
                .getFirst();
    }

    /** The interfaces of an instance, by device index. */
    private List<InstanceNetworkInterface> interfacesOf(String instance) {
        return described(instance).networkInterfaces().stream()
                .sorted(Comparator.comparing(each -> each.attachment().deviceIndex())).toList();
    }

    private NetworkInterface networkInterface(String id) {
        return ec2.describeNetworkInterfaces(request -> request.networkInterfaceIds(id)).networkInterfaces()
                .getFirst();
    }

    private List<String> interfaces() {
        return ec2.describeNetworkInterfaces(request -> request.filters(filter -> filter.name("vpc-id").values(vpc)))
                .networkInterfaces().stream().map(NetworkInterface::networkInterfaceId).sorted().toList();
    }

    private String associate(AllocateAddressResponse address, String networkInterface, String privateIp) {
        return ec2.associateAddress(request -> request.allocationId(address.allocationId())
                .networkInterfaceId(networkInterface).privateIpAddress(privateIp)).associationId();
    }

    private Address address(AllocateAddressResponse allocated) {
        return ec2.describeAddresses(request -> request.allocationIds(allocated.allocationId())).addresses().getFirst();
    }

    private AllocateAddressResponse elasticIp() {
        AllocateAddressResponse allocated = ec2.allocateAddress();
        cleanup.register(() -> {
            // An interface that goes with its instance gives the address back, and one that stays keeps it.
            String association = address(allocated).associationId();
            if (association != null) {
                ec2.disassociateAddress(request -> request.associationId(association));
            }
            ec2.releaseAddress(request -> request.allocationId(allocated.allocationId()));
        });
        return allocated;
    }

    private String existing(String subnet, String group) {
        String made = ec2.createNetworkInterface(request -> request.subnetId(subnet).groups(group)).networkInterface()
                .networkInterfaceId();
        cleanup.register(() -> ec2.deleteNetworkInterface(request -> request.networkInterfaceId(made)));
        return made;
    }

    private String subnet(String block, String zone) {
        String made = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock(block).availabilityZone(zone)).subnet()
                .subnetId();
        cleanup.register(() -> ec2.deleteSubnet(request -> request.subnetId(made)));
        return made;
    }

    private String group(String name) {
        String made = ec2.createSecurityGroup(request -> request.vpcId(vpc).groupName(name).description(name))
                .groupId();
        cleanup.register(() -> ec2.deleteSecurityGroup(request -> request.groupId(made)));
        return made;
    }
}
