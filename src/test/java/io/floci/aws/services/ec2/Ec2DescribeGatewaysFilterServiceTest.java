package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.Subnet;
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

/**
 * The DescribeInternetGateways and DescribeNatGateways filters whose names the service accepts, each answered from
 * what the gateway stores: a filter that does not match a gateway must leave it out, not return every gateway. The
 * names are those of the Filter.N list in the
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeInternetGateways.html">
 * DescribeInternetGateways</a> and
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeNatGateways.html">
 * DescribeNatGateways</a> API reference pages.
 */
class Ec2DescribeGatewaysFilterServiceTest implements Ec2FilterContract {

    private static final String REGION = "us-east-1";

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

    @Override
    public List<FilteredCall> filteredCalls() {
        createInternetGateways();
        createNatGateways();
        return List.of(
                new FilteredCall(withTag(Ec2Service.DESCRIBE_INTERNET_GATEWAYS_FILTER_NAMES),
                        this::internetGateways),
                new FilteredCall(withTag(Ec2Service.DESCRIBE_NAT_GATEWAYS_FILTER_NAMES), this::natGateways));
    }

    @Test
    void internetGatewayAttachmentFiltersReturnOnlyGatewaysAttachedAsAsked() {
        createInternetGateways();

        assertEquals(Set.of(attached.getInternetGatewayId()), internetGateways("attachment.state", "available"));
        assertEquals(Set.of(attached.getInternetGatewayId()),
                internetGateways("attachment.vpc-id", vpc.getVpcId()));
        assertEquals(Set.of(), internetGateways("attachment.state", "attaching"));
        assertEquals(Set.of(), internetGateways("attachment.vpc-id", "vpc-0123456789abcdef0"));
    }

    @Test
    void internetGatewayOwnerIdFilterReturnsOnlyGatewaysOfThatAccount() {
        createInternetGateways();

        assertEquals(Set.of(attached.getInternetGatewayId(), detached.getInternetGatewayId()),
                internetGateways("owner-id", attached.getOwnerId()));
        assertEquals(Set.of(), internetGateways("owner-id", "999999999999"));
    }

    @Test
    void natGatewayFiltersReturnOnlyGatewaysThatMatch() {
        createNatGateways();

        assertEquals(Set.of(privateGateway.getNatGatewayId(), otherGateway.getNatGatewayId()),
                natGateways("state", "available"));
        assertEquals(Set.of(), natGateways("state", "failed"));
        assertEquals(Set.of(privateGateway.getNatGatewayId()), natGateways("subnet-id", subnet.getSubnetId()));
        assertEquals(Set.of(otherGateway.getNatGatewayId()),
                natGateways("nat-gateway-id", otherGateway.getNatGatewayId()));
        assertEquals(Set.of(privateGateway.getNatGatewayId(), otherGateway.getNatGatewayId()),
                natGateways("vpc-id", vpc.getVpcId()));
        assertEquals(Set.of(), natGateways("vpc-id", "vpc-0123456789abcdef0"));
        assertEquals(Set.of(privateGateway.getNatGatewayId(), otherGateway.getNatGatewayId()),
                natGateways("connectivity-type", "private"));
        assertEquals(Set.of(), natGateways("connectivity-type", "public"));
    }

    /** Scoped to the two gateways with an internet-gateway-id filter: the default VPC has a gateway of its own. */
    private Set<String> internetGateways(String filterName, String... values) {
        List<Map.Entry<String, List<String>>> filters = List.of(
                new SimpleEntry<>("internet-gateway-id",
                        List.of(attached.getInternetGatewayId(), detached.getInternetGatewayId())),
                new SimpleEntry<>(filterName, List.of(values)));
        return service.describeInternetGateways(REGION, List.of(), filters).stream()
                .map(InternetGateway::getInternetGatewayId).collect(Collectors.toSet());
    }

    private Set<String> natGateways(String filterName, String... values) {
        List<Map.Entry<String, List<String>>> filters = List.of(new SimpleEntry<>(filterName, List.of(values)));
        return service.describeNatGateways(REGION, List.of(), filters).stream()
                .map(NatGateway::getNatGatewayId).collect(Collectors.toSet());
    }
}
