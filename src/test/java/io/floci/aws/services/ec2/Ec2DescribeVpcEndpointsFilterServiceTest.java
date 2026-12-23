package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcEndpoint;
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
 * The DescribeVpcEndpoints filters whose names the service accepts, each answered from what the endpoint stores: a
 * filter that does not match an endpoint must leave it out, not return every endpoint. The names are those of the
 * Filter.N list in the
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeVpcEndpoints.html">DescribeVpcEndpoints</a>
 * API reference page.
 */
class Ec2DescribeVpcEndpointsFilterServiceTest {

    private static final String REGION = "us-east-1";
    // A value that no endpoint has for any filter.
    private static final String NO_SUCH_VALUE = "floci-no-such-value";
    private static final String S3 = "com.amazonaws.us-east-1.s3";
    private static final String SQS = "com.amazonaws.us-east-1.sqs";

    private final Ec2Service service = mockModeService();

    // A Gateway endpoint on a route table and an Interface endpoint in a subnet, in a VPC of their own.
    private Vpc vpc;
    private Subnet subnet;
    private RouteTable routeTable;
    private VpcEndpoint gateway;
    private VpcEndpoint iface;

    private void createEndpoints() throws Exception {
        vpc = service.createVpc(REGION, "10.80.0.0/16", false);
        subnet = service.createSubnet(REGION, vpc.getVpcId(), "10.80.1.0/24", "us-east-1a");
        routeTable = service.createRouteTable(REGION, vpc.getVpcId());
        gateway = service.createVpcEndpoint(REGION, vpc.getVpcId(), S3, "Gateway",
                List.of(routeTable.getRouteTableId()), List.of(), List.of(), null, null,
                List.of(new Tag("Name", "gw")));
        iface = service.createVpcEndpoint(REGION, vpc.getVpcId(), SQS, "Interface", List.of(),
                List.of(subnet.getSubnetId()), List.of(), null, null, List.of(), List.of(), "dualstack");
    }

    @Test
    void serviceNameFilterReturnsOnlyEndpointsOfThatService() throws Exception {
        createEndpoints();

        assertEquals(Set.of(gateway.getVpcEndpointId()), described("service-name", S3));
        assertEquals(Set.of(iface.getVpcEndpointId()), described("service-name", SQS));
        assertEquals(both(), described("service-name", "com.amazonaws.us-east-1.*"));
        assertEquals(Set.of(), described("service-name", "com.amazonaws.us-east-1.ec2"));
    }

    @Test
    void endpointTypeAndIdFiltersReturnOnlyTheEndpointsAskedFor() throws Exception {
        createEndpoints();

        assertEquals(Set.of(gateway.getVpcEndpointId()), described("vpc-endpoint-type", "Gateway"));
        assertEquals(Set.of(iface.getVpcEndpointId()), described("vpc-endpoint-type", "Interface"));
        assertEquals(Set.of(), described("vpc-endpoint-type", "GatewayLoadBalancer"));
        assertEquals(Set.of(iface.getVpcEndpointId()), described("vpc-endpoint-id", iface.getVpcEndpointId()));
        assertEquals(Set.of(), described("vpc-endpoint-id", "vpce-0123456789abcdef0"));
    }

    @Test
    void ipAddressTypeFilterReturnsOnlyEndpointsOfThatAddressType() throws Exception {
        createEndpoints();

        assertEquals(Set.of(gateway.getVpcEndpointId()), described("ip-address-type", "ipv4"));
        assertEquals(Set.of(iface.getVpcEndpointId()), described("ip-address-type", "dualstack"));
        assertEquals(Set.of(), described("ip-address-type", "ipv6"));
    }

    @Test
    void stateFilterReturnsOnlyEndpointsInThatState() throws Exception {
        createEndpoints();

        assertEquals(both(), described("vpc-endpoint-state", gateway.getState()));
        assertEquals(Set.of(), described("vpc-endpoint-state", "deleted"));
    }

    @Test
    void routeTableAndSubnetFiltersReturnOnlyEndpointsWithThatAttachment() throws Exception {
        createEndpoints();

        assertEquals(Set.of(gateway.getVpcEndpointId()), described("route-table-id", routeTable.getRouteTableId()));
        assertEquals(Set.of(iface.getVpcEndpointId()), described("subnet-id", subnet.getSubnetId()));
        assertEquals(Set.of(), described("route-table-id", "rtb-0123456789abcdef0"));
        assertEquals(Set.of(), described("subnet-id", "subnet-0123456789abcdef0"));
    }

    @Test
    void serviceRegionFilterMatchesNoEndpointBecauseNoneStoresOne() throws Exception {
        createEndpoints();

        assertEquals(Set.of(), described("service-region", REGION));
    }

    @Test
    void tagFiltersReturnOnlyTheEndpointsThatCarryTheTag() throws Exception {
        createEndpoints();

        assertEquals(Set.of(gateway.getVpcEndpointId()), described("tag:Name", "gw"));
        assertEquals(Set.of(), described("tag:Name", "other"));
        assertEquals(Set.of(gateway.getVpcEndpointId()), described("tag-key", "Name"));
        assertEquals(Set.of(), described("tag-key", "Owner"));
        assertEquals(Set.of(gateway.getVpcEndpointId()), described("tag-value", "gw"));
    }

    @Test
    void noAcceptedFilterNameMatchesEveryEndpointForAValueNoEndpointHas() throws Exception {
        createEndpoints();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_VPC_ENDPOINTS_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingEverything = new ArrayList<>();
        for (String name : names) {
            if (described(name, NO_SUCH_VALUE).size() == both().size()) {
                matchingEverything.add(name);
            }
        }

        assertEquals(List.of(), matchingEverything);
    }

    @Test
    void aFilterWithoutValuesMatchesNoEndpointWhateverItsName() throws Exception {
        createEndpoints();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_VPC_ENDPOINTS_FILTER_NAMES);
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
    void aFilterNameNoVpcEndpointFilterTakesIsRefused() throws Exception {
        createEndpoints();

        AwsException refused = assertThrows(AwsException.class, () -> described("not-a-filter", "anything"));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
    }

    private Set<String> both() {
        return Set.of(gateway.getVpcEndpointId(), iface.getVpcEndpointId());
    }

    private Set<String> described(String filterName, String value) {
        return describedWithValues(filterName, List.of(value));
    }

    private Set<String> describedWithValues(String filterName, List<String> values) {
        List<Map.Entry<String, List<String>>> filters = List.of(
                new SimpleEntry<>("vpc-id", List.of(vpc.getVpcId())), new SimpleEntry<>(filterName, values));
        return service.describeVpcEndpoints(REGION, List.of(), filters).stream()
                .map(VpcEndpoint::getVpcEndpointId).collect(Collectors.toSet());
    }
}
