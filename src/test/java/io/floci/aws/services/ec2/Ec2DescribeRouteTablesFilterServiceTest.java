package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.RouteTable;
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
 * The DescribeRouteTables filters whose names the service accepts, each answered from what the table and its routes
 * store: a filter that does not match a table must leave it out, not return every table. The names are those of the
 * Filter.N list in the
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeRouteTables.html">DescribeRouteTables</a>
 * API reference page.
 */
class Ec2DescribeRouteTablesFilterServiceTest implements Ec2FilterContract {

    private static final String REGION = "us-east-1";
    private static final String PEERING_ID = "pcx-0123456789abcdef0";
    private static final String EGRESS_ONLY_GATEWAY_ID = "eigw-0123456789abcdef0";

    private final Ec2Service service = mockModeService();

    // The VPC's main table and two more the filters below tell apart. The account's default VPC shares the region,
    // so each lookup is scoped to this VPC with a vpc-id filter, which also joins two filters.
    private Vpc vpc;
    private RouteTable main;
    private RouteTable viaGateway;
    private RouteTable viaOthers;
    private String gatewayId;
    private String natGatewayId;

    private void createTables() throws Exception {
        vpc = service.createVpc(REGION, "10.60.0.0/16", false);
        main = service.describeRouteTables(REGION, List.of(), List.of(entry("vpc-id", vpc.getVpcId()))).getFirst();
        gatewayId = service.createInternetGateway(REGION).getInternetGatewayId();
        service.attachInternetGateway(REGION, gatewayId, vpc.getVpcId());
        viaGateway = service.createRouteTable(REGION, vpc.getVpcId());
        service.createRoute(REGION, viaGateway.getRouteTableId(), "10.61.0.0/16", null, null, gatewayId, null, null,
                null);
        Subnet subnet = service.createSubnet(REGION, vpc.getVpcId(), "10.60.1.0/24", "us-east-1a");
        natGatewayId = service.createNatGateway(REGION, subnet.getSubnetId(), null, "private", List.of())
                .getNatGatewayId();
        viaOthers = service.createRouteTable(REGION, vpc.getVpcId());
        service.createRoute(REGION, viaOthers.getRouteTableId(), "10.62.0.0/16", null, null, null, natGatewayId, null,
                null);
        service.createRoute(REGION, viaOthers.getRouteTableId(), "10.63.0.0/16", null, null, null, null, null,
                PEERING_ID);
        service.createRoute(REGION, viaOthers.getRouteTableId(), "10.64.0.0/16", null, null, null, null,
                EGRESS_ONLY_GATEWAY_ID, null);
    }

    @Override
    public List<FilteredCall> filteredCalls() throws Exception {
        createTables();
        return List.of(new FilteredCall(withTag(Ec2Service.DESCRIBE_ROUTE_TABLES_FILTER_NAMES), this::described));
    }

    @Test
    void routeDestinationCidrBlockFilterReturnsOnlyTablesWithThatRoute() throws Exception {
        createTables();

        assertEquals(Set.of(viaGateway.getRouteTableId()), described("route.destination-cidr-block", "10.61.0.0/16"));
        assertEquals(Set.of(viaOthers.getRouteTableId()), described("route.destination-cidr-block", "10.62.0.0/16"));
        assertEquals(allOfTheVpc(), described("route.destination-cidr-block", "10.60.0.0/16"));
        assertEquals(Set.of(), described("route.destination-cidr-block", "10.99.0.0/16"));
    }

    @Test
    void routeTargetFiltersReturnOnlyTablesWithARouteToThatTarget() throws Exception {
        createTables();

        assertEquals(Set.of(viaGateway.getRouteTableId()), described("route.gateway-id", gatewayId));
        assertEquals(allOfTheVpc(), described("route.gateway-id", "local"));
        assertEquals(Set.of(viaOthers.getRouteTableId()), described("route.nat-gateway-id", natGatewayId));
        assertEquals(Set.of(viaOthers.getRouteTableId()), described("route.vpc-peering-connection-id", PEERING_ID));
        assertEquals(Set.of(viaOthers.getRouteTableId()),
                described("route.egress-only-internet-gateway-id", EGRESS_ONLY_GATEWAY_ID));
        assertEquals(Set.of(), described("route.gateway-id", "igw-0123456789abcdef0"));
        assertEquals(Set.of(), described("route.nat-gateway-id", "nat-0123456789abcdef0"));
        assertEquals(Set.of(), described("route.vpc-peering-connection-id", "pcx-0fedcba9876543210"));
        assertEquals(Set.of(), described("route.egress-only-internet-gateway-id", "eigw-0fedcba9876543210"));
    }

    @Test
    void routeOriginFilterSeparatesTheRoutesATableCameWithFromTheOnesAddedToIt() throws Exception {
        createTables();

        assertEquals(allOfTheVpc(), described("route.origin", "CreateRouteTable"));
        assertEquals(Set.of(viaGateway.getRouteTableId(), viaOthers.getRouteTableId()),
                described("route.origin", "CreateRoute"));
        assertEquals(Set.of(), described("route.origin", "EnableVgwRoutePropagation"));
    }

    @Test
    void routeStateFilterSeparatesActiveRoutesFromBlackholes() throws Exception {
        createTables();

        assertEquals(allOfTheVpc(), described("route.state", "active"));
        assertEquals(Set.of(), described("route.state", "blackhole"));

        service.deleteNatGateway(REGION, natGatewayId);

        assertEquals(Set.of(viaOthers.getRouteTableId()), described("route.state", "blackhole"));
    }

    @Test
    void ownerIdFilterReturnsOnlyTablesOfThatAccount() throws Exception {
        createTables();

        assertEquals(allOfTheVpc(), described("owner-id", main.getOwnerId()));
        assertEquals(Set.of(), described("owner-id", "999999999999"));
    }

    @Test
    void associationRouteTableIdFilterReturnsOnlyTablesWithThatAssociation() throws Exception {
        createTables();

        assertEquals(Set.of(main.getRouteTableId()), described("association.route-table-id", main.getRouteTableId()));
        assertEquals(Set.of(), described("association.route-table-id", viaGateway.getRouteTableId()));
    }

    private Set<String> allOfTheVpc() {
        return Set.of(main.getRouteTableId(), viaGateway.getRouteTableId(), viaOthers.getRouteTableId());
    }

    private static Map.Entry<String, List<String>> entry(String name, String value) {
        return new SimpleEntry<>(name, List.of(value));
    }

    private Set<String> described(String filterName, String... values) {
        List<Map.Entry<String, List<String>>> filters = List.of(
                entry("vpc-id", vpc.getVpcId()), new SimpleEntry<>(filterName, List.of(values)));
        return service.describeRouteTables(REGION, List.of(), filters).stream()
                .map(RouteTable::getRouteTableId).collect(Collectors.toSet());
    }
}
