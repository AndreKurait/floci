package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Vpc;
import org.junit.jupiter.api.Test;

import java.util.AbstractMap.SimpleEntry;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.services.ec2.Ec2FilterContract.withTag;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The DescribeNetworkInterfaces filters whose names the service accepts, each answered from what the interface
 * stores: a filter that does not match an interface must leave it out, not return every interface. The names are
 * those of the Filter.N list in the
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeNetworkInterfaces.html">API
 * reference</a>.
 */
class Ec2DescribeNetworkInterfacesFilterServiceTest implements Ec2FilterContract {

    private static final String REGION = "us-east-1";
    private static final String IMAGE = "ami-1234567890abcdef0";

    private final Ec2Service service = mockModeService();

    // Four interfaces of one VPC the filters tell apart: a bare one in zone a, one in zone b with a secondary
    // address, a security group, a tag and two Elastic IPs, and the two an instance in zone c has.
    private Vpc vpc;
    private SecurityGroup group;
    private NetworkInterface plain;
    private NetworkInterface rich;
    private NetworkInterface primary;
    private NetworkInterface attached;
    private Address primaryAddress;
    private Address secondaryAddress;
    private Address primaryAssociation;
    private String instanceId;

    private void createInterfaces() {
        vpc = service.createVpc(REGION, "10.70.0.0/16", false);
        String zoneA = service.createSubnet(REGION, vpc.getVpcId(), "10.70.1.0/24", "us-east-1a").getSubnetId();
        String zoneB = service.createSubnet(REGION, vpc.getVpcId(), "10.70.2.0/24", "us-east-1b").getSubnetId();
        String zoneC = service.createSubnet(REGION, vpc.getVpcId(), "10.70.3.0/24", "us-east-1c").getSubnetId();
        group = service.createSecurityGroup(REGION, "ni-web", "web tier", vpc.getVpcId());

        plain = service.createNetworkInterface(REGION, zoneA, "plain interface", "10.70.1.10",
                List.of(), List.of(), List.of());
        rich = service.createNetworkInterface(REGION, zoneB, "rich interface", "10.70.2.20",
                List.of("10.70.2.21"), List.of(group.getGroupId()), List.of(new Tag("Name", "rich")));
        primaryAddress = service.allocateAddress(REGION);
        secondaryAddress = service.allocateAddress(REGION);
        primaryAssociation = service.associateAddress(REGION, primaryAddress.getAllocationId(), null,
                rich.getNetworkInterfaceId(), null);
        service.associateAddress(REGION, secondaryAddress.getAllocationId(), null,
                rich.getNetworkInterfaceId(), "10.70.2.21");

        instanceId = service.runInstances(REGION, IMAGE, "t3.micro", 1, 1, null, List.of(), zoneC,
                null, List.of(), null, null).getInstances().getFirst().getInstanceId();
        service.describeInstances(REGION, List.of(instanceId), Map.of());
        attached = service.createNetworkInterface(REGION, zoneC, "attached interface", null,
                List.of(), List.of(), List.of());
        service.attachNetworkInterface(REGION, attached.getNetworkInterfaceId(), instanceId, 1);
        primary = service.describeNetworkInterfaces(REGION, List.of(), Map.of("attachment.instance-id",
                        List.of(instanceId), "attachment.device-index", List.of("0")))
                .networkInterfaces().getFirst();
    }

    @Override
    public List<FilteredCall> filteredCalls() {
        createInterfaces();
        return List.of(
                new FilteredCall(withTag(Ec2Service.DESCRIBE_NETWORK_INTERFACES_FILTER_NAMES), this::described,
                        "group-name", "attachment.nothing", "ipv6-addresses"));
    }

    @Test
    void availabilityZoneFiltersKeepTheInterfacesOfThatZone() {
        createInterfaces();

        assertEquals(ids(plain), described("availability-zone", "us-east-1a"));
        assertEquals(ids(rich), described("availability-zone", "us-east-1b"));
        assertEquals(ids(primary, attached), described("availability-zone", "us-east-1c"));
        assertEquals(ids(plain), described("availability-zone-id", "use1-az1"));
        assertEquals(ids(rich), described("availability-zone-id", "use1-az2"));
        assertEquals(ids(primary, attached), described("availability-zone-id", "use1-az3"));
        assertEquals(Set.of(), described("availability-zone", "us-east-1d"));
    }

    @Test
    void addressFiltersLookAtEveryPrivateAddressOfTheInterface() {
        createInterfaces();

        assertEquals(ids(rich), described("addresses.private-ip-address", "10.70.2.21"));
        assertEquals(ids(rich), described("addresses.private-ip-address", "10.70.2.20"));
        assertEquals(ids(plain), described("addresses.private-ip-address", "10.70.1.10"));
        assertEquals(ids(rich), described("private-ip-address", "10.70.2.21"));
        assertEquals(Set.of(), described("addresses.private-ip-address", "10.70.9.9"));
        assertEquals(ids(rich), described("addresses.primary", "false"));
        assertEquals(allOfThem(), described("addresses.primary", "true"));
    }

    @Test
    void associationFiltersLookAtTheAddressOfThePrimaryPrivateAddress() {
        createInterfaces();

        assertEquals(ids(rich), described("association.allocation-id", primaryAddress.getAllocationId()));
        assertEquals(ids(rich), described("association.association-id", primaryAssociation.getAssociationId()));
        assertEquals(ids(rich), described("association.public-ip", primaryAddress.getPublicIp()));
        assertEquals(Set.of(), described("association.allocation-id", secondaryAddress.getAllocationId()));
        assertEquals(Set.of(), described("association.public-ip", secondaryAddress.getPublicIp()));
        assertEquals(Set.of(), described("association.allocation-id", "eipalloc-00000000000000000"));
    }

    @Test
    void addressesAssociationFiltersLookAtEveryPrivateAddressOfTheInterface() {
        createInterfaces();

        assertEquals(ids(rich), described("addresses.association.public-ip", primaryAddress.getPublicIp()));
        assertEquals(ids(rich), described("addresses.association.public-ip", secondaryAddress.getPublicIp()));
        assertEquals(ids(rich), described("addresses.association.owner-id", rich.getOwnerId()));
        assertEquals(Set.of(), described("addresses.association.public-ip", "198.51.100.1"));
        assertEquals(Set.of(), described("addresses.association.owner-id", "999999999999"));
    }

    @Test
    void attachmentFiltersKeepOnlyTheInterfacesAnInstanceHolds() {
        createInterfaces();
        NetworkInterface current = service.describeNetworkInterfaces(REGION, List.of(attached.getNetworkInterfaceId()),
                Map.of()).networkInterfaces().getFirst();
        String attachmentId = current.getAttachment().getAttachmentId();
        String attachTime = current.getAttachment().getAttachTime();

        assertEquals(ids(attached), described("attachment.attachment-id", attachmentId));
        assertEquals(ids(attached), described("attachment.device-index", "1"));
        assertEquals(ids(primary), described("attachment.device-index", "0"));
        assertEquals(ids(primary, attached), described("attachment.status", "attached"));
        assertEquals(ids(primary, attached), described("attachment.instance-id", instanceId));
        assertTrue(described("attachment.attach-time", attachTime).contains(attached.getNetworkInterfaceId()));
        assertFalse(described("attachment.attach-time", attachTime).contains(plain.getNetworkInterfaceId()));
        assertEquals(Set.of(), described("attachment.attach-time", "1999-01-01T00:00:00.000Z"));
        assertEquals(Set.of(), described("attachment.attachment-id", "eni-attach-00000000000000000"));
        assertEquals(Set.of(), described("attachment.status", "detached"));
    }

    @Test
    void deleteOnTerminationFilterSeparatesTheInterfacesAnInstanceKeeps() {
        createInterfaces();

        assertEquals(ids(attached), described("attachment.delete-on-termination", "false"));
        assertEquals(ids(primary), described("attachment.delete-on-termination", "true"));
    }

    @Test
    void sourceDestCheckFilterSeparatesTheInterfacesThatTurnedTheCheckOff() {
        createInterfaces();
        service.modifyNetworkInterfaceAttribute(REGION, rich.getNetworkInterfaceId(),
                new Ec2Service.NetworkInterfaceAttributeChange(List.of(), null, false, null, null), false);

        assertEquals(ids(rich), described("source-dest-check", "false"));
        assertEquals(ids(plain, primary, attached), described("source-dest-check", "true"));
    }

    @Test
    void operatorFiltersMatchNoInterfaceBecauseNoneIsManagedByAnOperator() {
        createInterfaces();

        assertEquals(Set.of(), described("operator.managed", "true"));
        assertEquals(Set.of(), described("operator.managed", "false"));
        assertEquals(Set.of(), described("operator.principal", "*"));
        assertEquals(Set.of(), described("requester-id", "*"));
    }

    private Set<String> ids(NetworkInterface... interfaces) {
        return List.of(interfaces).stream().map(NetworkInterface::getNetworkInterfaceId).collect(Collectors.toSet());
    }

    private Set<String> allOfThem() {
        return ids(plain, rich, primary, attached);
    }

    /** The interfaces of the test VPC the filter keeps, which leaves out the Region's default ones. */
    private Set<String> described(String filterName, String... values) {
        List<Map.Entry<String, List<String>>> filters = List.of(
                new SimpleEntry<>("vpc-id", List.of(vpc.getVpcId())), new SimpleEntry<>(filterName, List.of(values)));
        return service.describeNetworkInterfaces(REGION, List.of(), filters, 0, null).networkInterfaces().stream()
                .map(NetworkInterface::getNetworkInterfaceId).collect(Collectors.toSet());
    }
}
