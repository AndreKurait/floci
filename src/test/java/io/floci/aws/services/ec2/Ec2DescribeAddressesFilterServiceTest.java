package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Vpc;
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
 * The DescribeAddresses filters whose names the service accepts, each answered from what the address stores: a filter
 * that does not match an address must leave it out, not return every address. The names are those of the Filter.N
 * list in the
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeAddresses.html">DescribeAddresses</a>
 * API reference page.
 */
class Ec2DescribeAddressesFilterServiceTest {

    private static final String REGION = "us-east-1";
    private static final String IMAGE = "ami-1234567890abcdef0";
    // A value that no address has for any filter.
    private static final String NO_SUCH_VALUE = "floci-no-such-value";

    private final Ec2Service service = mockModeService();

    // One address on a standalone interface, tagged and in the Region's network border group, one on an instance and
    // one that is not associated.
    private NetworkInterface iface;
    private Address bound;
    private Address held;
    private Address loose;
    private String instanceId;

    private void createAddresses() {
        Vpc vpc = service.createVpc(REGION, "10.90.0.0/16", false);
        String subnetId = service.createSubnet(REGION, vpc.getVpcId(), "10.90.1.0/24", "us-east-1a").getSubnetId();
        iface = service.createNetworkInterface(REGION, subnetId, "address interface", "10.90.1.10",
                List.of(), List.of(), List.of());
        bound = service.allocateAddress(REGION, null, REGION);
        bound = service.associateAddress(REGION, bound.getAllocationId(), null, iface.getNetworkInterfaceId(), null);
        service.createTags(REGION, List.of(bound.getAllocationId()), List.of(new Tag("Name", "bound")));

        instanceId = service.runInstances(REGION, IMAGE, "t3.micro", 1, 1, null, List.of(), subnetId,
                null, List.of(), null, null).getInstances().getFirst().getInstanceId();
        service.describeInstances(REGION, List.of(instanceId), Map.of());
        held = service.associateAddress(REGION, service.allocateAddress(REGION).getAllocationId(), instanceId);
        loose = service.allocateAddress(REGION);
    }

    @Test
    void allocationIdAndPublicIpFiltersReturnOnlyTheAddressesAskedFor() {
        createAddresses();

        assertEquals(ids(bound), described("allocation-id", bound.getAllocationId()));
        assertEquals(ids(loose), described("public-ip", loose.getPublicIp()));
        assertEquals(ids(), described("allocation-id", "eipalloc-0123456789abcdef0"));
        assertEquals(ids(), described("public-ip", "198.51.100.1"));
    }

    @Test
    void associationFiltersReturnOnlyTheAddressesThatAreAssociated() {
        createAddresses();

        assertEquals(ids(bound), described("association-id", bound.getAssociationId()));
        assertEquals(ids(), described("association-id", "eipassoc-0123456789abcdef0"));
        assertEquals(ids(held), described("instance-id", instanceId));
        assertEquals(ids(), described("instance-id", "i-0123456789abcdef0"));
        assertEquals(ids(bound), described("network-interface-id", iface.getNetworkInterfaceId()));
        assertEquals(ids(), described("network-interface-id", "eni-0123456789abcdef0"));
        assertEquals(ids(bound), described("private-ip-address", "10.90.1.10"));
        assertEquals(ids(), described("private-ip-address", "10.90.1.99"));
    }

    @Test
    void interfaceOwnerFilterReturnsOnlyAddressesOnAnInterfaceOfThatOwner() {
        createAddresses();

        assertEquals(ids(bound), described("network-interface-owner-id", iface.getOwnerId()));
        assertEquals(ids(), described("network-interface-owner-id", "999999999999"));
    }

    @Test
    void networkBorderGroupAndDomainFiltersReturnOnlyTheAddressesThatHaveThem() {
        createAddresses();

        assertEquals(allOfThem(), described("network-border-group", REGION));
        assertEquals(ids(), described("network-border-group", "us-east-1-wl1"));
        assertEquals(allOfThem(), described("domain", "vpc"));
        assertEquals(ids(), described("domain", "standard"));
    }

    @Test
    void tagFiltersReturnOnlyTheAddressesThatCarryTheTag() {
        createAddresses();

        assertEquals(ids(bound), described("tag:Name", "bound"));
        assertEquals(ids(), described("tag:Name", "other"));
        assertEquals(ids(bound), described("tag-key", "Name"));
        assertEquals(ids(), described("tag-key", "Owner"));
        assertEquals(ids(bound), described("tag-value", "bound"));
    }

    @Test
    void noAcceptedFilterNameMatchesEveryAddressForAValueNoAddressHas() {
        createAddresses();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_ADDRESSES_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingEverything = new ArrayList<>();
        for (String name : names) {
            if (described(name, NO_SUCH_VALUE).size() == allOfThem().size()) {
                matchingEverything.add(name);
            }
        }

        assertEquals(List.of(), matchingEverything);
    }

    @Test
    void aFilterWithoutValuesMatchesNoAddressWhateverItsName() {
        createAddresses();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_ADDRESSES_FILTER_NAMES);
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
    void aFilterNameNoAddressFilterTakesIsRefused() {
        createAddresses();

        AwsException refused = assertThrows(AwsException.class, () -> described("not-a-filter", "anything"));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
    }

    private Set<String> ids(Address... addresses) {
        return List.of(addresses).stream().map(Address::getAllocationId).collect(Collectors.toSet());
    }

    private Set<String> allOfThem() {
        return ids(bound, held, loose);
    }

    private Set<String> described(String filterName, String... values) {
        return describedWithValues(filterName, List.of(values));
    }

    private Set<String> describedWithValues(String filterName, List<String> values) {
        List<Map.Entry<String, List<String>>> filters = List.of(new SimpleEntry<>(filterName, values));
        return service.describeAddresses(REGION, List.of(), filters).stream()
                .map(Address::getAllocationId).collect(Collectors.toSet());
    }
}
