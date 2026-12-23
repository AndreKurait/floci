package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.Subnet;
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
 * The DescribeInternetGateways and DescribeNatGateways filters whose names the service accepts, each answered from
 * what the gateway stores: a filter that does not match a gateway must leave it out, not return every gateway. The
 * names are those of the Filter.N list in the
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeInternetGateways.html">
 * DescribeInternetGateways</a> and
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeNatGateways.html">
 * DescribeNatGateways</a> API reference pages.
 */
class Ec2DescribeGatewaysFilterServiceTest {

    private static final String REGION = "us-east-1";
    // A value that no gateway has for any filter.
    private static final String NO_SUCH_VALUE = "floci-no-such-value";

    private final Ec2Service service = mockModeService();

    private Vpc vpc;
    private InternetGateway attached;
    private InternetGateway detached;
    private NatGateway privateGateway;
    private NatGateway otherGateway;
    private Subnet subnet;

    private void createInternetGateways() {
        vpc = service.createVpc(REGION, "10.65.0.0/16", false);
        attached = service.createInternetGateway(REGION);
        service.attachInternetGateway(REGION, attached.getInternetGatewayId(), vpc.getVpcId());
        detached = service.createInternetGateway(REGION);
    }

    private void createNatGateways() {
        vpc = service.createVpc(REGION, "10.66.0.0/16", false);
        subnet = service.createSubnet(REGION, vpc.getVpcId(), "10.66.1.0/24", "us-east-1a");
        Subnet otherSubnet = service.createSubnet(REGION, vpc.getVpcId(), "10.66.2.0/24", "us-east-1b");
        privateGateway = service.createNatGateway(REGION, subnet.getSubnetId(), null, "private", List.of());
        otherGateway = service.createNatGateway(REGION, otherSubnet.getSubnetId(), null, "private", List.of());
    }

    @Test
    void internetGatewayAttachmentFiltersReturnOnlyGatewaysAttachedAsAsked() {
        createInternetGateways();

        assertEquals(Set.of(attached.getInternetGatewayId()), describedInternetGateways("attachment.state", "available"));
        assertEquals(Set.of(attached.getInternetGatewayId()),
                describedInternetGateways("attachment.vpc-id", vpc.getVpcId()));
        assertEquals(Set.of(), describedInternetGateways("attachment.state", "attaching"));
        assertEquals(Set.of(), describedInternetGateways("attachment.vpc-id", "vpc-0123456789abcdef0"));
    }

    @Test
    void internetGatewayOwnerIdFilterReturnsOnlyGatewaysOfThatAccount() {
        createInternetGateways();

        assertEquals(Set.of(attached.getInternetGatewayId(), detached.getInternetGatewayId()),
                describedInternetGateways("owner-id", attached.getOwnerId()));
        assertEquals(Set.of(), describedInternetGateways("owner-id", "999999999999"));
    }

    @Test
    void noAcceptedInternetGatewayFilterNameMatchesEveryGatewayForAValueNoGatewayHas() {
        createInternetGateways();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_INTERNET_GATEWAYS_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingEverything = new ArrayList<>();
        for (String name : names) {
            if (describedInternetGateways(name, NO_SUCH_VALUE).size() == 2) {
                matchingEverything.add(name);
            }
        }

        assertEquals(List.of(), matchingEverything);
    }

    @Test
    void anInternetGatewayFilterWithoutValuesMatchesNoGatewayWhateverItsName() {
        createInternetGateways();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_INTERNET_GATEWAYS_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingSome = new ArrayList<>();
        for (String name : names) {
            if (!describedInternetGatewaysWithValues(name, List.of()).isEmpty()) {
                matchingSome.add(name);
            }
        }

        assertEquals(List.of(), matchingSome);
    }

    @Test
    void anInternetGatewayFilterNameNoneTakesIsRefused() {
        createInternetGateways();

        AwsException refused = assertThrows(AwsException.class,
                () -> describedInternetGateways("not-a-filter", "anything"));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
    }

    @Test
    void natGatewayFiltersReturnOnlyGatewaysThatMatch() {
        createNatGateways();

        assertEquals(Set.of(privateGateway.getNatGatewayId(), otherGateway.getNatGatewayId()),
                describedNatGateways("state", "available"));
        assertEquals(Set.of(), describedNatGateways("state", "failed"));
        assertEquals(Set.of(privateGateway.getNatGatewayId()), describedNatGateways("subnet-id", subnet.getSubnetId()));
        assertEquals(Set.of(otherGateway.getNatGatewayId()),
                describedNatGateways("nat-gateway-id", otherGateway.getNatGatewayId()));
        assertEquals(Set.of(privateGateway.getNatGatewayId(), otherGateway.getNatGatewayId()),
                describedNatGateways("vpc-id", vpc.getVpcId()));
        assertEquals(Set.of(), describedNatGateways("vpc-id", "vpc-0123456789abcdef0"));
        assertEquals(Set.of(privateGateway.getNatGatewayId(), otherGateway.getNatGatewayId()),
                describedNatGateways("connectivity-type", "private"));
        assertEquals(Set.of(), describedNatGateways("connectivity-type", "public"));
    }

    @Test
    void noAcceptedNatGatewayFilterNameMatchesEveryGatewayForAValueNoGatewayHas() {
        createNatGateways();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_NAT_GATEWAYS_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingEverything = new ArrayList<>();
        for (String name : names) {
            if (describedNatGateways(name, NO_SUCH_VALUE).size() == 2) {
                matchingEverything.add(name);
            }
        }

        assertEquals(List.of(), matchingEverything);
    }

    @Test
    void aNatGatewayFilterWithoutValuesMatchesNoGatewayWhateverItsName() {
        createNatGateways();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_NAT_GATEWAYS_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingSome = new ArrayList<>();
        for (String name : names) {
            if (!describedNatGatewaysWithValues(name, List.of()).isEmpty()) {
                matchingSome.add(name);
            }
        }

        assertEquals(List.of(), matchingSome);
    }

    @Test
    void aNatGatewayFilterNameNoneTakesIsRefused() {
        createNatGateways();

        AwsException refused = assertThrows(AwsException.class, () -> describedNatGateways("not-a-filter", "anything"));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
    }

    private Set<String> describedInternetGateways(String filterName, String value) {
        return describedInternetGatewaysWithValues(filterName, List.of(value));
    }

    /** Scoped to the two gateways with an internet-gateway-id filter: the default VPC has a gateway of its own. */
    private Set<String> describedInternetGatewaysWithValues(String filterName, List<String> values) {
        List<Map.Entry<String, List<String>>> filters = List.of(
                new SimpleEntry<>("internet-gateway-id",
                        List.of(attached.getInternetGatewayId(), detached.getInternetGatewayId())),
                new SimpleEntry<>(filterName, values));
        return service.describeInternetGateways(REGION, List.of(), filters).stream()
                .map(InternetGateway::getInternetGatewayId).collect(Collectors.toSet());
    }

    private Set<String> describedNatGateways(String filterName, String value) {
        return describedNatGatewaysWithValues(filterName, List.of(value));
    }

    private Set<String> describedNatGatewaysWithValues(String filterName, List<String> values) {
        List<Map.Entry<String, List<String>>> filters = List.of(new SimpleEntry<>(filterName, values));
        return service.describeNatGateways(REGION, List.of(), filters).stream()
                .map(NatGateway::getNatGatewayId).collect(Collectors.toSet());
    }
}
