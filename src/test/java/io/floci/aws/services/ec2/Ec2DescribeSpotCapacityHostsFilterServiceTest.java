package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.CapacityReservation;
import io.floci.aws.services.ec2.model.Host;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.SpotInstanceRequest;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.testing.Ec2ServiceFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.AbstractMap.SimpleEntry;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Spot request, Capacity Reservation and Dedicated Host describe filters whose names the service accepts, each
 * answered from what the resource stores: a filter that does not match must leave the resource out, not return every
 * one. The names are those of the Filter.N lists in the API reference of DescribeSpotInstanceRequests,
 * DescribeCapacityReservations and DescribeHosts.
 */
class Ec2DescribeSpotCapacityHostsFilterServiceTest {

    private static final String REGION = "us-east-1";
    // A value that nothing has for any filter.
    private static final String NO_SUCH_VALUE = "floci-no-such-value";

    private final Ec2Service service = Ec2ServiceFixtures.mockModeService();

    private String subnetId;
    private SecurityGroup group;
    private SpotInstanceRequest cheap;
    private SpotInstanceRequest dear;
    private CapacityReservation open;
    private CapacityReservation targeted;
    private Instant targetedEnd;
    private Host plain;
    private Host autoPlaced;

    @BeforeEach
    void createFixtures() {
        String vpcId = service.createVpc(REGION, "10.70.0.0/16", false).getVpcId();
        subnetId = service.createSubnet(REGION, vpcId, "10.70.1.0/24", REGION + "a").getSubnetId();
        group = service.createSecurityGroup(REGION, "spot-filters", "Spot filters", vpcId);
        cheap = service.requestSpotInstances(REGION, "0.05", 1, "one-time", null, "ami-test", "t3.micro", null,
                subnetId, List.of(group.getGroupId()), null, null, List.of(new Tag("Name", "cheap")), List.of(),
                null).getFirst();
        dear = service.requestSpotInstances(REGION, "0.07", 1, "persistent", null, "ami-test", "t3.small", null,
                subnetId, List.of(), null, null, List.of(), List.of(), null).getFirst();
        service.cancelSpotInstanceRequests(REGION, List.of(dear.getSpotInstanceRequestId()), false);

        targetedEnd = Instant.parse("2099-01-01T00:00:00Z");
        open = service.createCapacityReservation(REGION, "t3.micro", "Linux/UNIX", REGION + "a", null, 2, null, null,
                null, null, null, null, null, null);
        targeted = service.createCapacityReservation(REGION, "t3.small", "Windows", REGION + "b", null, 1, null,
                null, null, "limited", targetedEnd, "targeted", null, null);

        plain = service.allocateHosts(REGION, REGION + "a", "c5.large", null, 1, null, null, null, null, null)
                .getFirst();
        autoPlaced = service.allocateHosts(REGION, REGION + "b", "m5.large", null, 1, "on", null, null, null, null)
                .getFirst();
        service.releaseHost(REGION, autoPlaced.getHostId());
    }

    @Test
    void spotRequestFiltersAreAnsweredFromWhatTheRequestStores() {
        String cheapId = cheap.getSpotInstanceRequestId();
        String dearId = dear.getSpotInstanceRequestId();
        assertEquals(Set.of(dearId), spots("type", "persistent"));
        assertEquals(Set.of(cheapId), spots("type", "one-time"));
        assertEquals(Set.of(cheapId), spots("spot-price", "0.05"));
        assertEquals(Set.of(cheapId), spots("state", "active"));
        assertEquals(Set.of(dearId), spots("state", "cancelled"));
        assertEquals(Set.of(cheapId), spots("instance-id", cheap.getInstanceId()));
        assertEquals(Set.of(cheapId, dearId), spots("product-description", "Linux/UNIX"));
        assertEquals(Set.of(dearId), spots("launch.instance-type", "t3.small"));
        assertEquals(Set.of(cheapId, dearId), spots("launch.image-id", "ami-test"));
        assertEquals(Set.of(cheapId, dearId), spots("network-interface.subnet-id", subnetId));
        assertEquals(Set.of(cheapId), spots("launch.group-id", group.getGroupId()));
        assertEquals(Set.of(cheapId), spots("launch.group-name", group.getGroupName()));
        assertEquals(Set.of(cheapId), spots("status-code", "fulfilled"));
        assertEquals(Set.of(dearId), spots("status-code", "request-canceled-and-instance-running"));
        assertEquals(Set.of(cheapId), spots("status-message", "Your Spot Instance request is fulfilled."));
        assertEquals(Set.of(cheapId), spots("tag:Name", "cheap"));
        assertEquals(Set.of(cheapId), spots("tag-key", "Name"));
        assertEquals(Set.of(cheapId), spots("tag-value", "cheap"));
        assertTrue(spots("create-time", Ec2Service.ISO_FMT.format(cheap.getCreateTime())).contains(cheapId));
        assertEquals(Set.of(), spots("create-time", "2000-01-01T00:00:00.000Z"));
    }

    @Test
    void spotRequestNamesTheRequestDoesNotStoreMatchNoRequest() {
        for (String name : List.of("availability-zone-group", "fault-code", "fault-message", "launch-group",
                "launch.kernel-id", "launch.ramdisk-id", "launch.monitoring-enabled", "launched-availability-zone",
                "network-interface.description", "valid-from", "valid-until")) {
            assertEquals(Set.of(), spots(name, "*"), name);
        }
    }

    @Test
    void aFilterWithAValueNothingHasMatchesNoSpotRequestWhateverItsName() {
        for (String name : withTagName(Ec2Service.DESCRIBE_SPOT_INSTANCE_REQUESTS_FILTER_NAMES)) {
            assertEquals(Set.of(), spots(name, NO_SUCH_VALUE), name);
        }
    }

    @Test
    void aFilterWithoutValuesMatchesNoSpotRequestWhateverItsName() {
        for (String name : withTagName(Ec2Service.DESCRIBE_SPOT_INSTANCE_REQUESTS_FILTER_NAMES)) {
            assertEquals(Set.of(), spots(name), name);
        }
    }

    @Test
    void aSpotFilterNameAwsDoesNotDocumentIsRefused() {
        AwsException refused = assertThrows(AwsException.class, () -> spots("not-a-filter", "x"));
        assertEquals("InvalidParameterValue", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    @Test
    void capacityReservationFiltersAreAnsweredFromWhatTheReservationStores() {
        String openId = open.getCapacityReservationId();
        String targetedId = targeted.getCapacityReservationId();
        assertEquals(Set.of(targetedId), reservations("instance-match-criteria", "targeted"));
        assertEquals(Set.of(openId), reservations("instance-match-criteria", "open"));
        assertEquals(Set.of(targetedId), reservations("end-date-type", "limited"));
        assertEquals(Set.of(openId), reservations("end-date-type", "unlimited"));
        assertEquals(Set.of(targetedId), reservations("end-date", Ec2Service.ISO_FMT.format(targetedEnd)));
        assertTrue(reservations("start-date", Ec2Service.ISO_FMT.format(open.getStartDate())).contains(openId));
        assertEquals(Set.of(), reservations("start-date", "2000-01-01T00:00:00.000Z"));
        assertEquals(Set.of(openId), reservations("instance-type", "t3.micro"));
        assertEquals(Set.of(targetedId), reservations("instance-platform", "Windows"));
        assertEquals(Set.of(targetedId), reservations("availability-zone", REGION + "b"));
        assertEquals(Set.of(openId, targetedId), reservations("owner-id", open.getOwnerId()));
        assertEquals(Set.of(openId, targetedId), reservations("tenancy", "default"));
        assertEquals(Set.of(openId, targetedId), reservations("state", "active"));
    }

    @Test
    void aReservationWithoutAnOutpostOrPlacementGroupMatchesNoValueOfThoseFilters() {
        assertEquals(Set.of(), reservations("outpost-arn", "*"));
        assertEquals(Set.of(), reservations("placement-group-arn", "*"));
    }

    @Test
    void aFilterWithAValueNothingHasMatchesNoReservationWhateverItsName() {
        for (String name : withTagName(Ec2Service.DESCRIBE_CAPACITY_RESERVATIONS_FILTER_NAMES)) {
            assertEquals(Set.of(), reservations(name, NO_SUCH_VALUE), name);
        }
    }

    @Test
    void aFilterWithoutValuesMatchesNoReservationWhateverItsName() {
        for (String name : withTagName(Ec2Service.DESCRIBE_CAPACITY_RESERVATIONS_FILTER_NAMES)) {
            assertEquals(Set.of(), reservations(name), name);
        }
    }

    @Test
    void aReservationFilterNameAwsDoesNotDocumentIsRefused() {
        AwsException refused = assertThrows(AwsException.class, () -> reservations("not-a-filter", "x"));
        assertEquals("InvalidParameterValue", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    @Test
    void hostFiltersAreAnsweredFromWhatTheHostStores() {
        String plainId = plain.getHostId();
        String autoPlacedId = autoPlaced.getHostId();
        assertEquals(Set.of(autoPlacedId), hosts("auto-placement", "on"));
        assertEquals(Set.of(plainId), hosts("auto-placement", "off"));
        assertEquals(Set.of(plainId), hosts("availability-zone", REGION + "a"));
        assertEquals(Set.of(autoPlacedId), hosts("instance-type", "m5.large"));
        assertEquals(Set.of(autoPlacedId), hosts("state", "released"));
        assertEquals(Set.of(plainId), hosts("state", "available"));
    }

    @Test
    void hostNamesTheHostDoesNotStoreMatchNoHost() {
        assertEquals(Set.of(), hosts("client-token", "*"));
        assertEquals(Set.of(), hosts("host-reservation-id", "*"));
    }

    @Test
    void aFilterWithAValueNothingHasMatchesNoHostWhateverItsName() {
        for (String name : withTagName(Ec2Service.DESCRIBE_HOSTS_FILTER_NAMES)) {
            assertEquals(Set.of(), hosts(name, NO_SUCH_VALUE), name);
        }
    }

    @Test
    void aFilterWithoutValuesMatchesNoHostWhateverItsName() {
        for (String name : withTagName(Ec2Service.DESCRIBE_HOSTS_FILTER_NAMES)) {
            assertEquals(Set.of(), hosts(name), name);
        }
    }

    @Test
    void aHostFilterNameAwsDoesNotDocumentIsRefused() {
        AwsException refused = assertThrows(AwsException.class, () -> hosts("not-a-filter", "x"));
        assertEquals("InvalidParameterValue", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    private static Set<String> withTagName(Set<String> names) {
        Set<String> all = new TreeSet<>(names);
        all.add("tag:Name");
        return all;
    }

    private static List<Map.Entry<String, List<String>>> filter(String name, String... values) {
        return List.of(new SimpleEntry<>(name, List.of(values)));
    }

    private Set<String> spots(String name, String... values) {
        return ids(service.describeSpotInstanceRequests(REGION, List.of(), filter(name, values)),
                SpotInstanceRequest::getSpotInstanceRequestId);
    }

    private Set<String> reservations(String name, String... values) {
        return ids(service.describeCapacityReservations(REGION, List.of(), filter(name, values)),
                CapacityReservation::getCapacityReservationId);
    }

    private Set<String> hosts(String name, String... values) {
        return ids(service.describeHosts(REGION, List.of(), filter(name, values)), Host::getHostId);
    }

    private static <T> Set<String> ids(List<T> resources, Function<T, String> id) {
        return resources.stream().map(id).collect(Collectors.toSet());
    }
}
