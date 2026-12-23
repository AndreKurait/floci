package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.services.ec2.model.CapacityReservation;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.SpotInstanceRequest;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VolumeAttachment;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The DescribeInstances filters whose names the service accepts, each answered from what the instance has: a filter
 * that does not match an instance must leave it out, not return every instance, as a script that filters and then
 * stops or terminates what it found depends on. The names are those of the Filter.N list in the
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeInstances.html">API reference</a>.
 */
class Ec2DescribeInstancesFilterServiceTest {

    private static final String REGION = "us-east-1";
    private static final String IMAGE = "ami-1234567890abcdef0";
    private static final String NO_SUCH_VALUE = "floci-test-no-such-value";
    // The shape the responses write a timestamp in, which a filter value is compared with.
    private static final DateTimeFormatter RESPONSE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final MutableClock clock = new MutableClock();
    private final Ec2Service service = mockModeService(clock);

    @Test
    void noAcceptedNameReturnsEveryInstanceForAValueNoInstanceHas() {
        Instance first = launch("t3.micro");
        Instance second = launch("t3.small");
        Set<String> both = Set.of(first.getInstanceId(), second.getInstanceId());
        assertEquals(both, described());

        List<String> names = new ArrayList<>(new TreeSet<>(Ec2Service.DESCRIBE_INSTANCES_FILTER_NAMES));
        names.add("tag:Name");
        for (String name : names) {
            assertEquals(Set.of(), described(name, NO_SUCH_VALUE), name);
        }
    }

    @Test
    void aNameTheServiceHasNoValueForMatchesNoInstanceEvenForAWildcard() {
        launch("t3.micro");
        launch("t3.small");

        for (String name : Ec2InstanceFilters.NAMES_WITHOUT_VALUES) {
            assertEquals(Set.of(), described(name, "*"), name);
        }
    }

    @Test
    void aFilterKeepsTheInstancesThatHaveTheValueItIsGiven() {
        Instance micro = launch("t3.micro", null, "token-micro", List.of());
        Instance small = launch("t3.small", null, "token-small", List.of());

        assertEquals(Set.of(micro.getInstanceId()), described("instance-type", "t3.micro"));
        assertEquals(Set.of(small.getInstanceId()), described("instance-type", "t3.small"));
        assertEquals(Set.of(small.getInstanceId()), described("client-token", "token-small"));
        assertEquals(Set.of(micro.getInstanceId()), described("instance-id", micro.getInstanceId()));
        assertEquals(Set.of(micro.getInstanceId()), described("private-ip-address", micro.getPrivateIpAddress()));
        assertEquals(Set.of(small.getInstanceId()), described("network-interface.private-ip-address",
                small.getPrivateIpAddress()));
        assertEquals(Set.of(micro.getInstanceId(), small.getInstanceId()), described("image-id", IMAGE));
        assertEquals(Set.of(micro.getInstanceId(), small.getInstanceId()), described("instance-state-name", "running"));
        assertEquals(Set.of(micro.getInstanceId(), small.getInstanceId()), described("instance-state-code", "16"));
        assertEquals(Set.of(micro.getInstanceId(), small.getInstanceId()), described("owner-id", "000000000000"));
        assertEquals(Set.of(), described("instance-state-name", "stopped"));
        assertEquals(Set.of(), described("owner-id", "111111111111"));
    }

    @Test
    void reservationIdFilterKeepsTheInstancesOfThatLaunch() {
        Instance first = launch("t3.micro");
        Instance second = launch("t3.micro");

        String reservationId = service.describeInstances(REGION, List.of(first.getInstanceId()), Map.of())
                .getFirst().getReservationId();

        assertEquals(Set.of(first.getInstanceId()), described("reservation-id", reservationId));
        assertEquals(Set.of(), described("reservation-id", "r-00000000000000000"));
        assertEquals(Set.of(first.getInstanceId(), second.getInstanceId()), described("reservation-id", "r-*"));
    }

    @Test
    void aSpotRequestIdKeepsTheInstanceThatRequestLaunched() {
        launch("t3.micro");
        List<SpotInstanceRequest> requests = requestSpotInstances(2);
        SpotInstanceRequest first = requests.get(0);
        SpotInstanceRequest second = requests.get(1);
        Set<String> spotInstances = Set.of(first.getInstanceId(), second.getInstanceId());

        assertEquals(Set.of(first.getInstanceId()), described("spot-instance-request-id",
                first.getSpotInstanceRequestId()));
        assertEquals(spotInstances, described("spot-instance-request-id",
                first.getSpotInstanceRequestId(), second.getSpotInstanceRequestId()));
        assertEquals(spotInstances, described("spot-instance-request-id", "sir-*"));
        assertEquals(spotInstances, described("spot-instance-request-id", "*"));
        assertEquals(Set.of(), described("spot-instance-request-id", NO_SUCH_VALUE));
    }

    @Test
    void aSpotRequestLaunchedInstanceHasTheSpotLifecycleAndAnOnDemandOneHasNone() {
        Instance onDemand = launch("t3.micro");
        List<SpotInstanceRequest> requests = requestSpotInstances(2);
        Set<String> spotInstances = Set.of(requests.get(0).getInstanceId(), requests.get(1).getInstanceId());

        assertEquals(spotInstances, described("instance-lifecycle", "spot"));
        assertEquals(spotInstances, described("instance-lifecycle", "*"));
        assertTrue(described().contains(onDemand.getInstanceId()));
    }

    @Test
    void cancellingASpotRequestLeavesItsIdOnTheInstanceItLaunched() {
        SpotInstanceRequest request = requestSpotInstances(1).getFirst();

        service.cancelSpotInstanceRequests(REGION, List.of(request.getSpotInstanceRequestId()));

        assertEquals(Set.of(request.getInstanceId()), described("spot-instance-request-id",
                request.getSpotInstanceRequestId()));
    }

    @Test
    void valuesOfOneFilterAreAlternativesAndFiltersAreJoinedWithAnd() {
        Instance first = launch("t3.micro", null, "token-a", List.of());
        Instance second = launch("t3.micro", null, "token-b", List.of());
        Instance third = launch("t3.micro", null, "token-c", List.of());

        assertEquals(Set.of(first.getInstanceId(), third.getInstanceId()),
                described("client-token", "token-a", "token-c"));
        assertEquals(Set.of(second.getInstanceId()), described(Map.of(
                "client-token", List.of("token-a", "token-b"),
                "private-ip-address", List.of(second.getPrivateIpAddress(), third.getPrivateIpAddress()))));
        assertEquals(Set.of(), described(Map.of(
                "client-token", List.of("token-a"),
                "private-ip-address", List.of(second.getPrivateIpAddress()))));
    }

    @Test
    void valuesTakeWildcardsAndAreCaseSensitive() {
        Instance first = launch("t3.micro", null, "token-a", List.of());
        Instance second = launch("t3.micro", null, "token-b", List.of());

        assertEquals(Set.of(first.getInstanceId(), second.getInstanceId()), described("client-token", "token-?"));
        assertEquals(Set.of(second.getInstanceId()), described("client-token", "*-b"));
        assertEquals(Set.of(), described("client-token", "TOKEN-A"));
        assertEquals(Set.of(), described("client-token", "token-"));
    }

    @Test
    void launchTimeFilterKeepsTheInstancesLaunchedAtThatTime() {
        Instance early = launch("t3.micro");
        clock.advance(Duration.ofHours(1));
        Instance late = launch("t3.micro");

        assertEquals(Set.of(early.getInstanceId()), described("launch-time", responseTime(early)));
        assertEquals(Set.of(late.getInstanceId()), described("launch-time", responseTime(late)));
        assertEquals(Set.of(late.getInstanceId()), described("launch-time", "2026-01-01T01:*"));
        assertEquals(Set.of(early.getInstanceId()), described("launch-time", "2026-01-01T00:*"));
        assertEquals(Set.of(), described("launch-time", "2026-01-01T02:*"));
    }

    @Test
    void tagFiltersKeepTheTaggedInstances() {
        Instance alpha = launch("t3.micro", null, null, List.of(new Tag("Name", "alpha"), new Tag("Team", "red")));
        Instance beta = launch("t3.micro", null, null, List.of(new Tag("Name", "beta")));
        launch("t3.micro");

        assertEquals(Set.of(alpha.getInstanceId()), described("tag:Name", "alpha"));
        assertEquals(Set.of(alpha.getInstanceId(), beta.getInstanceId()), described("tag:Name", "*"));
        assertEquals(Set.of(alpha.getInstanceId()), described("tag-key", "Team"));
        assertEquals(Set.of(beta.getInstanceId()), described("tag-value", "beta"));
        assertEquals(Set.of(), described("tag:Name", NO_SUCH_VALUE));
    }

    @Test
    void platformFilterMatchesNoInstanceOfALinuxImage() {
        Instance instance = launch("t3.micro");

        assertEquals(Set.of(), described("platform", "windows"));
        assertEquals(Set.of(), described("platform", "*"));
        assertEquals(Set.of(instance.getInstanceId()), described("platform-details", "Linux/UNIX"));
        assertEquals(Set.of(), described("platform-details", "Windows"));
    }

    @Test
    void valuesEveryInstanceHasAreMatchedByThatValueAndNoOther() {
        Instance first = launch("t3.micro");
        Instance second = launch("t3.small");
        Set<String> both = Set.of(first.getInstanceId(), second.getInstanceId());

        assertEquals(both, described("hibernation-options.configured", "false"));
        assertEquals(Set.of(), described("hibernation-options.configured", "true"));
        assertEquals(both, described("enclave-options.enabled", "false"));
        assertEquals(Set.of(), described("enclave-options.enabled", "true"));
        assertEquals(both, described("maintenance-options.auto-recovery", "default"));
        assertEquals(Set.of(), described("maintenance-options.auto-recovery", "disabled"));
        assertEquals(both, described("private-dns-name-options.hostname-type", "ip-name"));
        assertEquals(Set.of(), described("private-dns-name-options.hostname-type", "resource-name"));
        assertEquals(both, described("metadata-options.http-tokens", "optional"));
        assertEquals(Set.of(), described("metadata-options.http-tokens", "required"));
        assertEquals(both, described("operator.managed", "false"));
        assertEquals(Set.of(), described("operator.managed", "true"));
        assertEquals(both, described("network-interface.operator.managed", "false"));
        assertEquals(Set.of(), described("network-interface.operator.managed", "true"));
        assertEquals(both, described("network-interface.ipv6-native", "false"));
        assertEquals(Set.of(), described("network-interface.ipv6-native", "true"));
        assertEquals(both, described("network-interface.deny-all-igw-traffic", "false"));
        assertEquals(Set.of(), described("network-interface.deny-all-igw-traffic", "true"));
    }

    @Test
    void blockDeviceFiltersKeepTheInstanceTheVolumeIsAttachedTo() {
        Instance withVolume = launch("t3.micro");
        Instance without = launch("t3.micro");
        Volume volume = service.createVolume(REGION, withVolume.getPlacement().getAvailabilityZone(), "gp3", 8,
                false, 0, null, null, List.of());
        VolumeAttachment attachment = service.attachVolume(REGION, volume.getVolumeId(),
                withVolume.getInstanceId(), "/dev/sdf");

        assertEquals(Set.of(withVolume.getInstanceId()),
                described("block-device-mapping.volume-id", volume.getVolumeId()));
        assertEquals(Set.of(withVolume.getInstanceId()), described("block-device-mapping.device-name", "/dev/sdf"));
        assertTrue(described("block-device-mapping.status", "attached").contains(withVolume.getInstanceId()));
        assertTrue(described("block-device-mapping.delete-on-termination",
                String.valueOf(attachment.isDeleteOnTermination())).contains(withVolume.getInstanceId()));
        assertEquals(Set.of(withVolume.getInstanceId()), described("block-device-mapping.attach-time",
                RESPONSE_TIME.format(attachment.getAttachTime())));
        assertEquals(Set.of(), described("block-device-mapping.volume-id", "vol-00000000000000000"));
        assertEquals(Set.of(), described("block-device-mapping.device-name", "/dev/sdz"));
        assertEquals(Set.of(), described("block-device-mapping.status", "detached"));
        assertEquals(Set.of(), described("block-device-mapping.attach-time", "1999-01-01T00:00:00.000Z"));
        assertEquals(Set.of(), described(Map.of("instance-id", List.of(without.getInstanceId()),
                "block-device-mapping.device-name", List.of("/dev/sdf"))));
    }

    @Test
    void elasticAddressFiltersKeepTheInstanceTheAddressIsAssociatedWith() {
        Instance associated = launch("t3.micro");
        launch("t3.micro");
        Address address = service.allocateAddress(REGION);
        Address result = service.associateAddress(REGION, address.getAllocationId(), associated.getInstanceId());

        Set<String> expected = Set.of(associated.getInstanceId());
        assertEquals(expected, described("network-interface.association.allocation-id", address.getAllocationId()));
        assertEquals(expected, described("network-interface.association.public-ip", address.getPublicIp()));
        assertEquals(expected, described("network-interface.association.association-id", result.getAssociationId()));
        assertEquals(expected, described("network-interface.addresses.association.allocation-id",
                address.getAllocationId()));
        assertEquals(expected, described("network-interface.addresses.association.public-ip", address.getPublicIp()));
        assertEquals(Set.of(), described("network-interface.association.allocation-id", "eipalloc-00000000000000000"));
        assertEquals(Set.of(), described("network-interface.association.public-ip", "198.51.100.1"));
    }

    @Test
    void capacityReservationFiltersKeepTheInstanceHoldingASlot() {
        CapacityReservation reservation = service.createCapacityReservation(REGION, "t3.micro", "Linux/UNIX",
                REGION + "a", null, 1, null, null, null, null, null, null, null, null);
        Instance reserved = launchInto(reservation.getCapacityReservationId());
        Instance other = launch("t3.small");

        assertEquals(Set.of(reserved.getInstanceId()),
                described("capacity-reservation-id", reservation.getCapacityReservationId()));
        assertEquals(Set.of(reserved.getInstanceId()), described(
                "capacity-reservation-specification.capacity-reservation-target.capacity-reservation-id",
                reservation.getCapacityReservationId()));
        assertEquals(Set.of(other.getInstanceId()),
                described("capacity-reservation-specification.capacity-reservation-preference", "open"));
        assertEquals(Set.of(), described("capacity-reservation-id", "cr-00000000000000000"));
    }

    @Test
    void networkInterfaceFiltersKeepTheInstanceAnInterfaceIsAttachedTo() {
        String subnetId = publicSubnet("10.61.0.0/24");
        Instance withInterface = launch("t3.micro", subnetId, null, List.of());
        Instance plain = launch("t3.micro", subnetId, null, List.of());
        NetworkInterface extra = service.createNetworkInterface(REGION, subnetId, "extra interface", null,
                List.of(), List.of(), List.of(new Tag("Role", "web")));
        service.attachNetworkInterface(REGION, extra.getNetworkInterfaceId(), withInterface.getInstanceId(), 1);

        Set<String> expected = Set.of(withInterface.getInstanceId());
        assertEquals(expected, described("network-interface.network-interface-id", extra.getNetworkInterfaceId()));
        assertEquals(expected, described("network-interface.description", "extra interface"));
        assertEquals(expected, described("network-interface.attachment.device-index", "1"));
        assertEquals(expected, described("network-interface.tag-key", "Role"));
        assertEquals(expected, described("network-interface.tag-value", "web"));
        assertEquals(Set.of(withInterface.getInstanceId(), plain.getInstanceId()),
                described("network-interface.attachment.device-index", "0"));
        assertEquals(Set.of(), described("network-interface.tag-key", "Other"));
        assertEquals(Set.of(), described("network-interface.network-interface-id", "eni-00000000000000000"));
    }

    private Instance launch(String instanceType) {
        return launch(instanceType, null, null, List.of());
    }

    /** Launches an instance and lets the mock launch complete, as the first describe call does. */
    private Instance launch(String instanceType, String subnetId, String clientToken, List<Tag> tags) {
        String instanceId = service.runInstances(REGION, IMAGE, instanceType, 1, 1, null, List.of(), subnetId,
                clientToken, tags, null, null).getInstances().getFirst().getInstanceId();
        return settled(instanceId);
    }

    private List<SpotInstanceRequest> requestSpotInstances(int count) {
        return service.requestSpotInstances(REGION, null, count, null, null, IMAGE, "t3.micro", null, null,
                List.of(), null, null, List.of(), List.of(), null);
    }

    private Instance launchInto(String capacityReservationId) {
        LaunchTemplateData.CapacityReservationSpecification specification =
                new LaunchTemplateData.CapacityReservationSpecification();
        LaunchTemplateData.CapacityReservationTarget target = new LaunchTemplateData.CapacityReservationTarget();
        target.setCapacityReservationId(capacityReservationId);
        specification.setCapacityReservationTarget(target);
        String instanceId = service.runInstances(REGION, IMAGE, "t3.micro", 1, 1, null, List.of(), null, null,
                List.of(), null, null, null, null, 0, null, null, null, null, false, null, null, null,
                false, null, specification).getInstances().getFirst().getInstanceId();
        return settled(instanceId);
    }

    private Instance settled(String instanceId) {
        return service.describeInstances(REGION, List.of(instanceId), Map.of()).getFirst().getInstances().getFirst();
    }

    private String publicSubnet(String cidr) {
        String subnetId = service.createSubnet(REGION, service.createVpc(REGION, cidr, false).getVpcId(),
                cidr, REGION + "a").getSubnetId();
        service.modifySubnetAttribute(REGION, subnetId, "mapPublicIpOnLaunch", "true");
        return subnetId;
    }

    private Set<String> described() {
        return described(Map.of());
    }

    private Set<String> described(String filterName, String... values) {
        return described(Map.of(filterName, List.of(values)));
    }

    private Set<String> described(Map<String, List<String>> filters) {
        return service.describeInstances(REGION, List.of(), filters).stream()
                .flatMap(reservation -> reservation.getInstances().stream())
                .map(Instance::getInstanceId).collect(Collectors.toSet());
    }

    private static String responseTime(Instance instance) {
        return RESPONSE_TIME.format(instance.getLaunchTime());
    }
}
