package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcPeeringConnection;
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
 * The DescribeVpcPeeringConnections filters whose names the service accepts, each answered from what the connection
 * stores: a filter that does not match a connection must leave it out, not return every connection. The names are
 * those of the Filter.N list in the
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeVpcPeeringConnections.html">DescribeVpcPeeringConnections</a>
 * API reference page.
 */
class Ec2DescribeVpcPeeringConnectionsFilterServiceTest {

    private static final String REGION = "us-east-1";
    // A value that no connection has for any filter.
    private static final String NO_SUCH_VALUE = "floci-no-such-value";
    private static final String OTHER_ACCOUNT = "111122223333";
    private static final String OTHER_VPC = "vpc-0fedcba9876543210";

    private final Ec2Service service = mockModeService();

    // The first VPC asks the second to peer and the second asks the first, and the second request is accepted. The
    // third connection goes to a VPC of another account in another Region, which this store does not hold.
    private Vpc first;
    private Vpc second;
    private VpcPeeringConnection requested;
    private VpcPeeringConnection accepted;
    private VpcPeeringConnection remote;

    private void createConnections() throws Exception {
        first = service.createVpc(REGION, "10.81.0.0/16", false);
        second = service.createVpc(REGION, "10.82.0.0/16", false);
        requested = service.createVpcPeeringConnection(REGION, first.getVpcId(), second.getVpcId(), null, null,
                List.of(new Tag("Name", "requested")));
        accepted = service.createVpcPeeringConnection(REGION, second.getVpcId(), first.getVpcId(), null, null,
                List.of());
        service.acceptVpcPeeringConnection(REGION, accepted.getVpcPeeringConnectionId());
        remote = service.createVpcPeeringConnection(REGION, first.getVpcId(), OTHER_VPC, OTHER_ACCOUNT, "us-west-2",
                List.of());
    }

    @Test
    void connectionIdFilterReturnsOnlyThatConnection() throws Exception {
        createConnections();

        assertEquals(Set.of(requested.getVpcPeeringConnectionId()),
                described("vpc-peering-connection-id", requested.getVpcPeeringConnectionId()));
        assertEquals(Set.of(), described("vpc-peering-connection-id", "pcx-0123456789abcdef0"));
    }

    @Test
    void statusFiltersReturnOnlyConnectionsInThatStatus() throws Exception {
        createConnections();

        assertEquals(Set.of(accepted.getVpcPeeringConnectionId()), described("status-code", "active"));
        assertEquals(Set.of(requested.getVpcPeeringConnectionId(), remote.getVpcPeeringConnectionId()),
                described("status-code", "pending-acceptance"));
        assertEquals(Set.of(), described("status-code", "rejected"));
        assertEquals(Set.of(accepted.getVpcPeeringConnectionId()), described("status-message", "Active"));
        assertEquals(Set.of(remote.getVpcPeeringConnectionId()),
                described("status-message", "Pending Acceptance by " + OTHER_ACCOUNT));
        assertEquals(Set.of(), described("status-message", "Expired"));
    }

    @Test
    void requesterFiltersReturnOnlyConnectionsWithThatRequester() throws Exception {
        createConnections();

        assertEquals(Set.of(requested.getVpcPeeringConnectionId(), remote.getVpcPeeringConnectionId()),
                described("requester-vpc-info.vpc-id", first.getVpcId()));
        assertEquals(Set.of(accepted.getVpcPeeringConnectionId()),
                described("requester-vpc-info.vpc-id", second.getVpcId()));
        assertEquals(Set.of(requested.getVpcPeeringConnectionId(), remote.getVpcPeeringConnectionId()),
                described("requester-vpc-info.cidr-block", "10.81.0.0/16"));
        assertEquals(Set.of(accepted.getVpcPeeringConnectionId()),
                described("requester-vpc-info.cidr-block", "10.82.0.0/16"));
        assertEquals(Set.of(), described("requester-vpc-info.cidr-block", "10.99.0.0/16"));
        assertEquals(all(), described("requester-vpc-info.owner-id", first.getOwnerId()));
        assertEquals(Set.of(), described("requester-vpc-info.owner-id", OTHER_ACCOUNT));
        assertEquals(all(), described("requester-vpc-info.region", REGION));
        assertEquals(Set.of(), described("requester-vpc-info.region", "us-west-2"));
    }

    @Test
    void accepterFiltersReturnOnlyConnectionsWithThatAccepter() throws Exception {
        createConnections();

        assertEquals(Set.of(requested.getVpcPeeringConnectionId()),
                described("accepter-vpc-info.vpc-id", second.getVpcId()));
        assertEquals(Set.of(accepted.getVpcPeeringConnectionId()),
                described("accepter-vpc-info.vpc-id", first.getVpcId()));
        assertEquals(Set.of(requested.getVpcPeeringConnectionId()),
                described("accepter-vpc-info.cidr-block", "10.82.0.0/16"));
        assertEquals(Set.of(accepted.getVpcPeeringConnectionId()),
                described("accepter-vpc-info.cidr-block", "10.81.0.0/16"));
        assertEquals(Set.of(), described("accepter-vpc-info.cidr-block", "10.99.0.0/16"));
        assertEquals(Set.of(remote.getVpcPeeringConnectionId()),
                described("accepter-vpc-info.owner-id", OTHER_ACCOUNT));
        assertEquals(Set.of(remote.getVpcPeeringConnectionId()),
                described("accepter-vpc-info.region", "us-west-2"));
        assertEquals(Set.of(requested.getVpcPeeringConnectionId(), accepted.getVpcPeeringConnectionId()),
                described("accepter-vpc-info.region", REGION));
    }

    @Test
    void expirationTimeFilterMatchesNoConnectionBecauseNoneStoresOne() throws Exception {
        createConnections();

        assertEquals(Set.of(), described("expiration-time", "2026-12-31T00:00:00.000Z"));
    }

    @Test
    void tagFiltersReturnOnlyTheConnectionsThatCarryTheTag() throws Exception {
        createConnections();

        assertEquals(Set.of(requested.getVpcPeeringConnectionId()), described("tag:Name", "requested"));
        assertEquals(Set.of(), described("tag:Name", "other"));
        assertEquals(Set.of(requested.getVpcPeeringConnectionId()), described("tag-key", "Name"));
        assertEquals(Set.of(), described("tag-key", "Owner"));
        assertEquals(Set.of(requested.getVpcPeeringConnectionId()), described("tag-value", "requested"));
    }

    @Test
    void noAcceptedFilterNameMatchesEveryConnectionForAValueNoConnectionHas() throws Exception {
        createConnections();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_VPC_PEERING_CONNECTIONS_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingEverything = new ArrayList<>();
        for (String name : names) {
            if (described(name, NO_SUCH_VALUE).size() == all().size()) {
                matchingEverything.add(name);
            }
        }

        assertEquals(List.of(), matchingEverything);
    }

    @Test
    void aFilterWithoutValuesMatchesNoConnectionWhateverItsName() throws Exception {
        createConnections();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_VPC_PEERING_CONNECTIONS_FILTER_NAMES);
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
    void aFilterNameNoPeeringConnectionFilterTakesIsRefused() throws Exception {
        createConnections();

        AwsException refused = assertThrows(AwsException.class, () -> described("not-a-filter", "anything"));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
    }

    private Set<String> all() {
        return Set.of(requested.getVpcPeeringConnectionId(), accepted.getVpcPeeringConnectionId(),
                remote.getVpcPeeringConnectionId());
    }

    private Set<String> described(String filterName, String value) {
        return describedWithValues(filterName, List.of(value));
    }

    private Set<String> describedWithValues(String filterName, List<String> values) {
        List<Map.Entry<String, List<String>>> filters = List.of(new SimpleEntry<>(filterName, values));
        return service.describeVpcPeeringConnections(REGION, List.of(), filters).stream()
                .map(VpcPeeringConnection::getVpcPeeringConnectionId).collect(Collectors.toSet());
    }
}
