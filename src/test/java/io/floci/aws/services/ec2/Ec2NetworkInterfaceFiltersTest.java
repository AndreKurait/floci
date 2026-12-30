package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.services.ec2.model.NetworkInterface;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.Ec2ServiceFixtures.ACCOUNT;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The filters of the
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeNetworkInterfaces.html">API reference</a>,
 * each finding the interfaces that have the value and no other.
 */
class Ec2NetworkInterfaceFiltersTest {

    private static final String REGION = "us-east-1";

    private final Ec2Service service = mockModeService();

    // In one VPC: a bare interface in zone a, one in zone b with a second address and two Elastic IP addresses, and
    // the two of an instance in zone c, its primary one and one attached later.
    private String vpcId;
    private NetworkInterface plain;
    private NetworkInterface rich;
    private NetworkInterface primary;
    private NetworkInterface attached;
    private Address firstAddress;
    private Address secondAddress;

    @BeforeEach
    void createInterfaces() {
        vpcId = service.createVpc(REGION, "10.70.0.0/16", false).getVpcId();
        String zoneC = subnet("10.70.3.0/24", "us-east-1c");
        String plainId = service.createNetworkInterface(REGION, subnet("10.70.1.0/24", "us-east-1a"), "plain",
                "10.70.1.10", List.of(), List.of(), List.of()).getNetworkInterfaceId();
        String richId = service.createNetworkInterface(REGION, subnet("10.70.2.0/24", "us-east-1b"), "rich",
                "10.70.2.20", List.of("10.70.2.21"), List.of(), List.of()).getNetworkInterfaceId();
        firstAddress = service.associateAddress(REGION, service.allocateAddress(REGION).getAllocationId(), null,
                richId, null);
        secondAddress = service.associateAddress(REGION, service.allocateAddress(REGION).getAllocationId(), null,
                richId, "10.70.2.21");
        String instanceId = service.runInstances(REGION, "ami-test", "t3.micro", 1, 1, null, List.of(), zoneC, null,
                List.of(), null, null).getInstances().getFirst().getInstanceId();
        service.describeInstances(REGION, List.of(instanceId), Map.of());
        String attachedId = service.createNetworkInterface(REGION, zoneC, "attached", null, List.of(), List.of(),
                List.of()).getNetworkInterfaceId();
        service.attachNetworkInterface(REGION, attachedId, instanceId, 1);
        plain = described(plainId);
        rich = described(richId);
        attached = described(attachedId);
        primary = service.describeNetworkInterfaces(REGION, List.of(), Map.of("subnet-id", List.of(zoneC)))
                .networkInterfaces().stream()
                .filter(ni -> !ni.getNetworkInterfaceId().equals(attachedId)).findFirst().orElseThrow();
    }

    @Test
    void zoneAndAddressFilters() {
        finds("availability-zone", "us-east-1a", plain);
        finds("availability-zone", "us-east-1c", primary, attached);
        finds("availability-zone", "us-east-1z");
        finds("availability-zone-id", "use1-az2", rich);
        finds("addresses.private-ip-address", "10.70.2.20", rich);
        finds("addresses.private-ip-address", "10.70.2.21", rich);
        finds("addresses.primary", "false", rich);
        finds("addresses.primary", "true", plain, rich, primary, attached);
    }

    @Test
    void associationFiltersReadThePrimaryAddressAndAddressesOnesEveryAddress() {
        finds("association.allocation-id", firstAddress.getAllocationId(), rich);
        finds("association.allocation-id", secondAddress.getAllocationId());
        finds("association.association-id", firstAddress.getAssociationId(), rich);
        finds("association.association-id", secondAddress.getAssociationId());
        finds("association.public-ip", firstAddress.getPublicIp(), rich);
        finds("association.public-ip", secondAddress.getPublicIp());
        finds("association.ip-owner-id", ACCOUNT, rich);
        finds("addresses.association.public-ip", firstAddress.getPublicIp(), rich);
        finds("addresses.association.public-ip", secondAddress.getPublicIp(), rich);
        finds("addresses.association.owner-id", ACCOUNT, rich);
    }

    @Test
    void sourceDestCheckFilter() {
        service.modifyNetworkInterfaceAttribute(REGION, rich.getNetworkInterfaceId(),
                new Ec2Service.NetworkInterfaceAttributeChange(List.of(), null, false, null, null), false);

        finds("source-dest-check", "false", rich);
        finds("source-dest-check", "true", plain, primary, attached);
    }

    @Test
    void aNameNoInterfaceHasAValueForFindsNone() {
        finds("operator.managed", "true");
        finds("operator.managed", "false", plain, rich, primary, attached);
        for (String name : List.of("operator.principal", "requester-id", "association.public-dns-name")) {
            finds(name, "*");
        }
    }

    @Test
    void noFilterFindsAnInterfaceForAValueNoneHas() {
        assertEquals(List.of(), Stream.concat(Ec2Service.DESCRIBE_NETWORK_INTERFACES_FILTER_NAMES.stream(),
                Stream.of("tag:Name")).filter(name -> !found(name, "no-such-value").isEmpty()).toList());
    }

    private void finds(String filter, String value, NetworkInterface... expected) {
        assertEquals(Stream.of(expected).map(NetworkInterface::getNetworkInterfaceId).collect(Collectors.toSet()),
                found(filter, value), filter + "=" + value);
    }

    /** The interfaces of the test's VPC that the filter finds, so without those of the Region's default VPC. */
    private Set<String> found(String filter, String value) {
        List<Map.Entry<String, List<String>>> filters = List.of(Map.entry("vpc-id", List.of(vpcId)),
                Map.entry(filter, List.of(value)));
        return service.describeNetworkInterfaces(REGION, List.of(), filters, 0, null).networkInterfaces().stream()
                .map(NetworkInterface::getNetworkInterfaceId).collect(Collectors.toSet());
    }

    private NetworkInterface described(String id) {
        return service.describeNetworkInterfaces(REGION, List.of(id), Map.of()).networkInterfaces().getFirst();
    }

    private String subnet(String cidr, String zone) {
        return service.createSubnet(REGION, vpcId, cidr, zone).getSubnetId();
    }
}
