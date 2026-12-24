package io.floci.aws.services.ec2;

import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.GetSubnetCidrReservationsResponse;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ec2.model.NetworkInterfaceIpv6Address;
import software.amazon.awssdk.services.ec2.model.SubnetCidrReservation;
import software.amazon.awssdk.services.ec2.model.Tag;

import java.net.UnknownHostException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static io.floci.aws.testing.Ec2Ipv6Fixtures.subnetPrefix;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The CIDR reservations of subnets through the AWS SDK. */
@QuarkusTest
class Ec2SubnetCidrReservationIntegrationTest {

    private static final String ACCOUNT = "555566668133";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ec2;
    private String vpc;
    private String prefix;

    @BeforeEach
    void aVpcWithAnIpv6Block() throws UnknownHostException {
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_WEST_2);
        cleanup.register(ec2::close);
        vpc = ec2.createVpc(request -> request.cidrBlock("10.95.0.0/16").amazonProvidedIpv6CidrBlock(true))
                .vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(request -> request.vpcId(vpc)));
        prefix = subnetPrefix(ec2.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock());
    }

    @Test
    void aReservationIsKeptWithItsTagsUntilItIsDeleted() {
        String subnet = subnet("10.95.1.0/24");
        SubnetCidrReservation made = ec2.createSubnetCidrReservation(request -> request.subnetId(subnet)
                .cidr("10.95.1.77/28").reservationType("prefix").description("for prefixes")
                .tagSpecifications(tags -> tags.resourceType("subnet-cidr-reservation")
                        .tags(Tag.builder().key("use").value("nodes").build()))).subnetCidrReservation();
        assertTrue(made.subnetCidrReservationId().matches("scr-[0-9a-f]{17}"), made.subnetCidrReservationId());
        assertEquals("10.95.1.64/28", made.cidr());
        assertEquals(subnet, made.subnetId());
        assertEquals("prefix", made.reservationTypeAsString());
        assertEquals("for prefixes", made.description());
        assertEquals(ACCOUNT, made.ownerId());
        assertEquals(List.of(Tag.builder().key("use").value("nodes").build()), made.tags());
        withIpv6(subnet);
        SubnetCidrReservation wide = reserve(subnet, prefix.toUpperCase() + ":ABCD:0:0:1/80", "explicit");
        assertEquals(prefix + ":abcd::/80", wide.cidr());

        GetSubnetCidrReservationsResponse all = ec2.getSubnetCidrReservations(request -> request.subnetId(subnet));
        assertEquals(List.of(made), all.subnetIpv4CidrReservations());
        assertEquals(List.of(wide), all.subnetIpv6CidrReservations());
        assertEquals(List.of(made), named(subnet, "reservationType", "prefix"));
        assertEquals(List.of(), named(subnet, "reservationType", "explicit"));
        assertEquals(List.of(made), named(subnet, "tag:use", "no*"));
        assertEquals(List.of(made), named(subnet, "tag-key", "use"));
        assertEquals(List.of(made), named(subnet, "subnet-id", subnet));
        assertError("InvalidParameterValue", () -> named(subnet, "cidr", "10.95.1.64/28"));

        String id = made.subnetCidrReservationId();
        ec2.createTags(request -> request.resources(id).tags(Tag.builder().key("use").value("pods").build()));
        assertEquals("pods", named(subnet, "tag-key", "use").getFirst().tags().getFirst().value());
        assertEquals("subnet-cidr-reservation", ec2.describeTags(request -> request.filters(filter ->
                filter.name("resource-id").values(id))).tags().getFirst().resourceTypeAsString());
        assertError("DryRunOperation", () -> ec2.deleteSubnetCidrReservation(request ->
                request.subnetCidrReservationId(id).dryRun(true)));
        SubnetCidrReservation deleted = ec2.deleteSubnetCidrReservation(request -> request
                .subnetCidrReservationId(id)).deletedSubnetCidrReservation();
        assertEquals(made.toBuilder().tags(Tag.builder().key("use").value("pods").build()).build(), deleted);
        assertEquals(List.of(), reserved(subnet));
        String gone = "InvalidSubnetCidrReservationID.NotFound";
        assertError(gone, () -> ec2.deleteSubnetCidrReservation(request -> request.subnetCidrReservationId(id)));
        assertError(gone, () -> ec2.createTags(request -> request.resources(id).tags(Tag.builder().key("use")
                .value("none").build())));
    }

    @Test
    void aRangeHasToBeTheSubnetsAndNoOtherReservations() {
        String subnet = subnet("10.95.1.0/24");
        reserve(subnet, "10.95.1.64/28", "explicit");
        for (String cidr : List.of("10.95.2.0/28", "10.95.0.0/16", "2001:db8::/80", "10.95.1.64/29", "10.95.1.0/24",
                "10.95.1.300/28", "10.95.1.16")) {
            assertError("InvalidParameterValue", () -> reserve(subnet, cidr, "explicit"));
        }
        assertError("InvalidParameterValue", () -> reserve(subnet, "10.95.1.16/28", "Prefix"));
        assertError("MissingParameter", () -> reserve(subnet, "10.95.1.16/28", null));
        assertError("MissingParameter", () -> reserve(subnet, null, "explicit"));
        assertError("InvalidSubnetID.NotFound", () -> reserve("subnet-00000000", "10.95.1.16/28", "explicit"));
        assertError("InvalidSubnetID.NotFound", () -> reserved("subnet-00000000"));
        assertError("DryRunOperation", () -> ec2.createSubnetCidrReservation(request -> request.subnetId(subnet)
                .cidr("10.95.1.16/28").reservationType("explicit").dryRun(true)));
        assertEquals(1, reserved(subnet).size());
    }

    @Test
    void theReservationsOfASubnetAreListedInPages() {
        String subnet = subnet("10.95.1.0/24");
        for (int block = 0; block < 6; block++) {
            reserve(subnet, "10.95.1." + block * 16 + "/28", "explicit");
        }
        GetSubnetCidrReservationsResponse first = ec2.getSubnetCidrReservations(request -> request.subnetId(subnet)
                .maxResults(5));
        assertEquals(5, first.subnetIpv4CidrReservations().size());
        GetSubnetCidrReservationsResponse second = ec2.getSubnetCidrReservations(request -> request.subnetId(subnet)
                .maxResults(5).nextToken(first.nextToken()));
        assertEquals("10.95.1.80/28", second.subnetIpv4CidrReservations().getFirst().cidr());
        assertNull(second.nextToken());
        assertError("InvalidParameterValue", () -> ec2.getSubnetCidrReservations(request -> request.subnetId(subnet)
                .maxResults(4)));
    }

    @Test
    void aReservedAddressIsOnlyGivenToWhoNamesIt() {
        String subnet = subnet("10.95.1.0/28");
        assertEquals(11, available(subnet));
        String id = reserve(subnet, "10.95.1.8/29", "explicit").subnetCidrReservationId();
        assertEquals(11, available(subnet));
        Set<String> given = new HashSet<>();
        for (int each = 0; each < 4; each++) {
            given.add(network(subnet, null).privateIpAddress());
        }
        assertEquals(Set.of("10.95.1.4", "10.95.1.5", "10.95.1.6", "10.95.1.7"), given);
        assertError("InsufficientFreeAddressesInSubnet", () -> network(subnet, null));
        assertEquals("10.95.1.9", network(subnet, "10.95.1.9").privateIpAddress());
        assertEquals(6, available(subnet));

        ec2.deleteSubnetCidrReservation(request -> request.subnetCidrReservationId(id));
        assertEquals("10.95.1.8", network(subnet, null).privateIpAddress());
        reserve(subnet, "10.95.1.8/29", "prefix");
        assertEquals(0, available(subnet));
    }

    @Test
    void anIpv6AddressComesFromOutsideTheReservedRangesAndTheirBlockStays() {
        String subnet = subnet("10.95.1.0/24");
        String association = withIpv6(subnet);
        String half = prefix + "::/65";
        String quarter = prefix + ":8000::/66";
        String id = reserve(subnet, half, "explicit").subnetCidrReservationId();
        String other = reserve(subnet, quarter, "prefix").subnetCidrReservationId();
        String eni = network(subnet, null).networkInterfaceId();
        ec2.assignIpv6Addresses(request -> request.networkInterfaceId(eni).ipv6AddressCount(20));
        List<String> given = ec2.describeNetworkInterfaces(request -> request.networkInterfaceIds(eni))
                .networkInterfaces().getFirst().ipv6Addresses().stream()
                .map(NetworkInterfaceIpv6Address::ipv6Address).toList();
        assertEquals(20, given.size());
        for (String address : given) {
            assertTrue(CidrCanonicalizer.contains(prefix + ":c000::/66", address), address);
        }
        ec2.unassignIpv6Addresses(request -> request.networkInterfaceId(eni).ipv6Addresses(given));
        ec2.deleteSubnetCidrReservation(request -> request.subnetCidrReservationId(other));

        assertError("DependencyViolation", () -> ec2.disassociateSubnetCidrBlock(request -> request
                .associationId(association)));
        ec2.deleteSubnetCidrReservation(request -> request.subnetCidrReservationId(id));
        ec2.disassociateSubnetCidrBlock(request -> request.associationId(association));
    }

    /** Of the eleven addresses of the subnet, one is left. */
    @Test
    void anInterfaceEndpointGetsNoReservedAddress() {
        String subnet = subnet("10.95.1.0/28");
        reserve(subnet, "10.95.1.8/29", "explicit");
        reserve(subnet, "10.95.1.6/31", "prefix");
        reserve(subnet, "10.95.1.5/32", "explicit");
        String endpoint = ec2.createVpcEndpoint(request -> request.vpcId(vpc).vpcEndpointType("Interface")
                .serviceName("com.amazonaws.us-west-2.sqs").subnetIds(subnet)).vpcEndpoint().vpcEndpointId();
        cleanup.register(() -> ec2.deleteVpcEndpoints(request -> request.vpcEndpointIds(endpoint)));
        assertEquals("10.95.1.4", ec2.describeNetworkInterfaces(request -> request.filters(filter ->
                filter.name("subnet-id").values(subnet))).networkInterfaces().getFirst().privateIpAddress());
    }

    @Test
    void aReservationEndsWithItsSubnet() {
        String subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.95.1.0/24")).subnet().subnetId();
        String id = reserve(subnet, "10.95.1.8/29", "explicit").subnetCidrReservationId();
        ec2.createTags(request -> request.resources(id).tags(Tag.builder().key("use").value("x").build()));
        ec2.deleteSubnet(request -> request.subnetId(subnet));
        assertError("InvalidSubnetCidrReservationID.NotFound", () -> ec2.deleteSubnetCidrReservation(request ->
                request.subnetCidrReservationId(id)));
        assertFalse(ec2.describeTags().tags().stream().anyMatch(tag -> id.equals(tag.resourceId())));
    }

    private String subnet(String cidrBlock) {
        String subnet = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock(cidrBlock)).subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(request -> request.subnetId(subnet)));
        return subnet;
    }

    private String withIpv6(String subnet) {
        return ec2.associateSubnetCidrBlock(request -> request.subnetId(subnet).ipv6CidrBlock(prefix + "::/64"))
                .ipv6CidrBlockAssociation().associationId();
    }

    private NetworkInterface network(String subnet, String address) {
        NetworkInterface made = ec2.createNetworkInterface(request -> request.subnetId(subnet)
                .privateIpAddress(address)).networkInterface();
        cleanup.register(() -> ec2.deleteNetworkInterface(request -> request
                .networkInterfaceId(made.networkInterfaceId())));
        return made;
    }

    private SubnetCidrReservation reserve(String subnet, String cidr, String type) {
        return ec2.createSubnetCidrReservation(request -> request.subnetId(subnet).cidr(cidr).reservationType(type))
                .subnetCidrReservation();
    }

    private List<SubnetCidrReservation> reserved(String subnet) {
        return ec2.getSubnetCidrReservations(request -> request.subnetId(subnet)).subnetIpv4CidrReservations();
    }

    private List<SubnetCidrReservation> named(String subnet, String filter, String value) {
        return ec2.getSubnetCidrReservations(request -> request.subnetId(subnet).filters(with -> with.name(filter)
                .values(value))).subnetIpv4CidrReservations();
    }

    private int available(String subnet) {
        return ec2.describeSubnets(request -> request.subnetIds(subnet)).subnets().getFirst()
                .availableIpAddressCount();
    }

    private static void assertError(String code, Runnable call) {
        assertEquals(code, assertThrows(Ec2Exception.class, call::run).awsErrorDetails().errorCode());
    }
}
