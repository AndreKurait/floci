package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import io.floci.aws.testing.Ec2Ipv6Fixtures;
import org.junit.jupiter.api.Test;

import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The DescribeSubnets filters whose names the service accepts, each answered from what the subnet stores or, where
 * Floci has only one possible value, from that value: a filter that does not match a subnet must leave it out, not
 * return every subnet. The names are those of the Filter.N list in the
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeSubnets.html">DescribeSubnets</a>
 * API reference page.
 */
class Ec2DescribeSubnetsFilterServiceTest {

    private static final String REGION = "us-east-1";
    // A value that no subnet has for any filter.
    private static final String NO_SUCH_VALUE = "floci-no-such-value";

    private final Ec2Service service = mockModeService();

    // The three subnets of one VPC the filters below tell apart. The account's default subnets share the
    // region, so each lookup is scoped to this VPC with a vpc-id filter, which also joins two filters.
    private Vpc vpc;
    private Subnet inZoneA;
    private Subnet inZoneB;
    private Subnet small;

    private void createSubnets() throws Exception {
        vpc = service.createVpc(REGION, "10.50.0.0/16", false, true);
        String vpcCidr = vpc.getIpv6CidrBlockAssociationSet().getFirst().getIpv6CidrBlock();
        inZoneA = service.createSubnet(REGION, vpc.getVpcId(), "10.50.1.0/24", "us-east-1a", null,
                Ec2Ipv6Fixtures.subnetPrefix(vpcCidr) + "::/64");
        inZoneB = service.createSubnet(REGION, vpc.getVpcId(), "10.50.2.0/24", "us-east-1b");
        small = service.createSubnet(REGION, vpc.getVpcId(), "10.50.3.0/28", "us-east-1a");
    }

    @Test
    void availabilityZoneIdFilterReturnsOnlySubnetsInThatZone() throws Exception {
        createSubnets();

        assertEquals(Set.of(inZoneA.getSubnetId(), small.getSubnetId()), described("availability-zone-id", "use1-az1"));
        assertEquals(Set.of(inZoneB.getSubnetId()), described("availability-zone-id", "use1-az2"));
        assertEquals(Set.of(inZoneB.getSubnetId()), described("availabilityZoneId", "use1-az2"));
        assertEquals(Set.of(), described("availability-zone-id", "use1-az3"));
    }

    @Test
    void availableIpAddressCountFilterReturnsOnlySubnetsWithThatManyFreeAddresses() throws Exception {
        createSubnets();

        assertEquals(Set.of(inZoneA.getSubnetId(), inZoneB.getSubnetId()),
                described("available-ip-address-count", "251"));
        assertEquals(Set.of(small.getSubnetId()), described("available-ip-address-count", "11"));
        assertEquals(Set.of(), described("available-ip-address-count", "12"));
    }

    @Test
    void availableIpAddressCountFilterCountsTheAddressesAnInstanceTook() throws Exception {
        createSubnets();
        service.runInstances(REGION, "ami-1234567890abcdef0", "t3.micro", 1, 1, null, List.of(),
                inZoneB.getSubnetId(), null, List.of(), null, null);

        assertEquals(Set.of(inZoneA.getSubnetId()), described("available-ip-address-count", "251"));
        assertEquals(Set.of(inZoneB.getSubnetId()), described("available-ip-address-count", "250"));
    }

    @Test
    void mapPublicIpOnLaunchFilterSeparatesSubnetsThatAssignAPublicAddress() throws Exception {
        createSubnets();
        service.modifySubnetAttribute(REGION, inZoneA.getSubnetId(), "mapPublicIpOnLaunch", "true");

        assertEquals(Set.of(inZoneA.getSubnetId()), described("map-public-ip-on-launch", "true"));
        assertEquals(Set.of(inZoneB.getSubnetId(), small.getSubnetId()), described("map-public-ip-on-launch", "false"));
    }

    @Test
    void enableDns64FilterSeparatesSubnetsThatSynthesizeIpv6Addresses() throws Exception {
        createSubnets();
        service.modifySubnetAttribute(REGION, inZoneB.getSubnetId(), "enableDns64", "true");

        assertEquals(Set.of(inZoneB.getSubnetId()), described("enable-dns64", "true"));
        assertEquals(Set.of(inZoneA.getSubnetId(), small.getSubnetId()), described("enable-dns64", "false"));
    }

    @Test
    void mapCustomerOwnedIpOnLaunchFilterSeparatesSubnetsThatAssignACustomerOwnedAddress() throws Exception {
        createSubnets();
        service.modifySubnetAttribute(REGION, small.getSubnetId(), "mapCustomerOwnedIpOnLaunch", "true");

        assertEquals(Set.of(small.getSubnetId()), described("map-customer-owned-ip-on-launch", "true"));
        assertEquals(Set.of(inZoneA.getSubnetId(), inZoneB.getSubnetId()),
                described("map-customer-owned-ip-on-launch", "false"));
    }

    @Test
    void ownerIdFilterReturnsOnlySubnetsOfThatAccount() throws Exception {
        createSubnets();

        assertEquals(allOfTheVpc(), described("owner-id", inZoneA.getOwnerId()));
        assertEquals(Set.of(), described("owner-id", "999999999999"));
    }

    @Test
    void subnetArnFilterReturnsOnlyThatSubnet() throws Exception {
        createSubnets();

        assertEquals(Set.of(inZoneB.getSubnetId()), described("subnet-arn", inZoneB.getSubnetArn()));
        assertEquals(Set.of(), described("subnet-arn", inZoneB.getSubnetArn() + "0"));
    }

    @Test
    void ipv6CidrBlockAssociationFiltersReturnOnlySubnetsWithThatAssociation() throws Exception {
        createSubnets();
        VpcIpv6CidrBlockAssociation association = inZoneA.getIpv6CidrBlockAssociationSet().getFirst();

        assertEquals(Set.of(inZoneA.getSubnetId()),
                described("ipv6-cidr-block-association.ipv6-cidr-block", association.getIpv6CidrBlock()));
        assertEquals(Set.of(inZoneA.getSubnetId()),
                described("ipv6-cidr-block-association.association-id", association.getAssociationId()));
        assertEquals(Set.of(inZoneA.getSubnetId()),
                described("ipv6-cidr-block-association.state", association.getIpv6CidrBlockState()));
        assertEquals(Set.of(), described("ipv6-cidr-block-association.ipv6-cidr-block", "2600:1f18:ffff:ffff::/64"));
        assertEquals(Set.of(), described("ipv6-cidr-block-association.association-id", "subnet-cidr-assoc-0"));
        assertEquals(Set.of(), described("ipv6-cidr-block-association.state", "disassociated"));
    }

    @Test
    void privateDnsNameOptionsOnLaunchFiltersReturnOnlySubnetsWithThoseOptions() throws Exception {
        createSubnets();
        service.modifySubnetAttribute(REGION, inZoneB.getSubnetId(), "privateDnsHostnameTypeOnLaunch", "resource-name");
        service.modifySubnetAttribute(REGION, small.getSubnetId(), "enableResourceNameDnsARecordOnLaunch", "true");
        service.modifySubnetAttribute(REGION, inZoneA.getSubnetId(), "enableResourceNameDnsAAAARecordOnLaunch", "true");

        assertEquals(Set.of(inZoneB.getSubnetId()),
                described("private-dns-name-options-on-launch.hostname-type", "resource-name"));
        assertEquals(Set.of(inZoneA.getSubnetId(), small.getSubnetId()),
                described("private-dns-name-options-on-launch.hostname-type", "ip-name"));
        assertEquals(Set.of(small.getSubnetId()),
                described("private-dns-name-options-on-launch.enable-resource-name-dns-a-record", "true"));
        assertEquals(Set.of(inZoneA.getSubnetId()),
                described("private-dns-name-options-on-launch.enable-resource-name-dns-aaaa-record", "true"));
    }

    @Test
    void ipv6NativeFilterMatchesNoSubnetBecauseNoneIsIpv6Only() throws Exception {
        createSubnets();

        assertEquals(allOfTheVpc(), described("ipv6-native", "false"));
        assertEquals(Set.of(), described("ipv6-native", "true"));
    }

    @Test
    void filtersForWhatNoSubnetCarriesMatchNoSubnet() throws Exception {
        createSubnets();

        for (String name : List.of("customer-owned-ipv4-pool", "outpost-arn", "enable-lni-at-device-index")) {
            assertEquals(Set.of(), describedAccountWide(name, "*"), name);
        }
    }

    @Test
    void noAcceptedFilterNameMatchesEverySubnetForAValueNoSubnetHas() throws Exception {
        createSubnets();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_SUBNETS_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingEverything = new ArrayList<>();
        for (String name : names) {
            if (described(name, NO_SUCH_VALUE).size() == allOfTheVpc().size()) {
                matchingEverything.add(name);
            }
        }

        assertEquals(List.of(), matchingEverything);
    }

    @Test
    void aFilterWithoutValuesMatchesNoSubnetWhateverItsName() throws Exception {
        createSubnets();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_SUBNETS_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingSome = new ArrayList<>();
        for (String name : names) {
            if (!describedWithValues(name, List.of()).isEmpty()) {
                matchingSome.add(name);
            }
        }

        assertEquals(List.of(), matchingSome);
    }

    @Test
    void aFilterNameNoSubnetFilterTakesIsRefused() throws Exception {
        createSubnets();

        AwsException refused = assertThrows(AwsException.class, () -> described("not-a-filter", "anything"));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
    }

    private Set<String> allOfTheVpc() {
        return Set.of(inZoneA.getSubnetId(), inZoneB.getSubnetId(), small.getSubnetId());
    }

    private Set<String> described(String filterName, String value) {
        return describedWithValues(filterName, List.of(value));
    }

    private Set<String> describedWithValues(String filterName, List<String> values) {
        List<Map.Entry<String, List<String>>> filters = List.of(
                new SimpleEntry<>("vpc-id", List.of(vpc.getVpcId())), new SimpleEntry<>(filterName, values));
        return service.describeSubnets(REGION, List.of(), filters).stream()
                .map(Subnet::getSubnetId).collect(Collectors.toSet());
    }

    /** Across every subnet of the region, the default VPC's included. */
    private Set<String> describedAccountWide(String filterName, String value) {
        List<Map.Entry<String, List<String>>> filters = List.of(new SimpleEntry<>(filterName, List.of(value)));
        return service.describeSubnets(REGION, List.of(), filters).stream()
                .map(Subnet::getSubnetId).collect(Collectors.toSet());
    }
}
