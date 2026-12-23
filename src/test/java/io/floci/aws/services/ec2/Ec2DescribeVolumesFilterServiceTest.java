package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VolumeAttachment;
import io.floci.aws.services.ec2.model.VolumeModification;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The DescribeVolumes and DescribeVolumesModifications filters whose names the service accepts, each answered from what
 * the volume or modification stores: a filter that does not match a volume must leave it out, not return every volume.
 * The names are those of the Filter.N lists in the API reference pages for
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeVolumes.html">DescribeVolumes</a> and
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeVolumesModifications.html">DescribeVolumesModifications</a>.
 */
class Ec2DescribeVolumesFilterServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ZONE_A = "us-east-1a";
    private static final String ZONE_B = "us-east-1b";
    // The shape the responses write a timestamp in, which a filter value is compared with.
    private static final DateTimeFormatter RESPONSE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final MutableClock clock = new MutableClock();
    private final Ec2Service service = mockModeService(clock);

    @Test
    void snapshotIdFilterReturnsOnlyVolumesCreatedFromThatSnapshot() {
        Volume source = volume(ZONE_A, 8);
        Snapshot snapshot = service.createSnapshot(REGION, source.getVolumeId(), "backup", List.of(), false);
        Volume restored = service.createVolume(REGION, ZONE_A, "gp3", 8, false, 0, null,
                snapshot.getSnapshotId(), List.of());
        volume(ZONE_A, 8);

        assertEquals(Set.of(restored.getVolumeId()), described("snapshot-id", snapshot.getSnapshotId()));
        assertEquals(Set.of(restored.getVolumeId()), described("snapshot-id", "snap-*"));
        assertEquals(Set.of(), described("snapshot-id", "snap-0000000000000000000"));
    }

    @Test
    void sizeFilterReturnsOnlyVolumesOfThatSizeInGiB() {
        Volume small = volume(ZONE_A, 8);
        Volume largeOne = volume(ZONE_A, 16);
        Volume largeTwo = volume(ZONE_B, 16);

        assertEquals(Set.of(small.getVolumeId()), described("size", "8"));
        assertEquals(Set.of(largeOne.getVolumeId(), largeTwo.getVolumeId()), described("size", "16"));
        assertEquals(Set.of(), described("size", "9"));
    }

    @Test
    void createTimeFilterReturnsOnlyVolumesCreatedAtThatTime() {
        Volume early = volume(ZONE_A, 8);
        clock.advance(Duration.ofHours(1));
        Volume late = volume(ZONE_A, 8);

        assertEquals(Set.of(early.getVolumeId()), described("create-time", responseTime(early.getCreateTime())));
        assertEquals(Set.of(late.getVolumeId()), described("create-time", responseTime(late.getCreateTime())));
        assertEquals(Set.of(late.getVolumeId()), described("create-time", "2026-01-01T01:*"));
        assertEquals(Set.of(), described("create-time", "2026-01-01T02:*"));
    }

    @Test
    void multiAttachEnabledFilterSeparatesVolumesEnabledForMultiAttachFromTheRest() {
        Volume shared = service.createVolume(REGION, ZONE_A, "io2", 8, false, 3000, null, null, List.of());
        service.modifyVolume(REGION, shared.getVolumeId(), null, null, null, null, true, false);
        Volume plain = volume(ZONE_A, 8);

        assertEquals(Set.of(shared.getVolumeId()), described("multi-attach-enabled", "true"));
        assertEquals(Set.of(plain.getVolumeId()), described("multi-attach-enabled", "false"));
    }

    @Test
    void availabilityZoneIdFilterReturnsOnlyVolumesInThatZone() {
        Volume inA = volume(ZONE_A, 8);
        Volume inB = volume(ZONE_B, 8);

        assertEquals(Set.of(inA.getVolumeId()), described("availability-zone-id", "use1-az1"));
        assertEquals(Set.of(inB.getVolumeId()), described("availability-zone-id", "use1-az2"));
        assertEquals(Set.of(), described("availability-zone-id", "use1-az3"));
    }

    @Test
    void attachTimeFilterReturnsOnlyVolumesAttachedAtThatTime() {
        Instance instance = runningInstance();
        String zone = instance.getPlacement().getAvailabilityZone();
        Volume first = volume(zone, 8);
        Volume second = volume(zone, 8);
        volume(zone, 8);
        VolumeAttachment firstAttachment = service.attachVolume(REGION, first.getVolumeId(),
                instance.getInstanceId(), "/dev/sdf");
        clock.advance(Duration.ofHours(1));
        VolumeAttachment secondAttachment = service.attachVolume(REGION, second.getVolumeId(),
                instance.getInstanceId(), "/dev/sdg");

        assertEquals(Set.of(first.getVolumeId()),
                described("attachment.attach-time", responseTime(firstAttachment.getAttachTime())));
        assertEquals(Set.of(second.getVolumeId()),
                described("attachment.attach-time", responseTime(secondAttachment.getAttachTime())));
        assertEquals(Set.of(second.getVolumeId()), described("attachment.attach-time", "2026-01-01T01:*"));
        assertEquals(Set.of(), described("attachment.attach-time", "2026-01-01T02:*"));
    }

    @Test
    void fastRestoredFilterMatchesNoVolumeThatWasCreatedFromASnapshotWithoutFastRestore() {
        Volume source = volume(ZONE_A, 8);
        Snapshot snapshot = service.createSnapshot(REGION, source.getVolumeId(), "backup", List.of(), false);
        Volume restored = service.createVolume(REGION, ZONE_A, "gp3", 8, false, 0, null,
                snapshot.getSnapshotId(), List.of());

        assertEquals(Set.of(), described("fast-restored", "true"));
        assertEquals(Set.of(source.getVolumeId(), restored.getVolumeId()), described("fast-restored", "false"));
    }

    @Test
    void operatorManagedFilterMatchesNoVolumeThatNoServiceManages() {
        Volume one = volume(ZONE_A, 8);
        Volume two = volume(ZONE_B, 8);

        assertEquals(Set.of(), described("operator.managed", "true"));
        assertEquals(Set.of(one.getVolumeId(), two.getVolumeId()), described("operator.managed", "false"));
    }

    @Test
    void operatorPrincipalFilterMatchesNoVolumeThatNoServiceManages() {
        volume(ZONE_A, 8);
        volume(ZONE_B, 8);

        assertEquals(Set.of(), described("operator.principal", "*"));
        assertEquals(Set.of(), described("operator.principal", "ebs.amazonaws.com"));
    }

    @Test
    void startTimeFilterReturnsOnlyModificationsThatStartedAtThatTime() {
        Volume early = volume(ZONE_A, 8);
        Volume late = volume(ZONE_A, 8);
        VolumeModification earlyMod = service.modifyVolume(REGION, early.getVolumeId(), 16, null, null, null,
                null, false);
        clock.advance(Duration.ofHours(1));
        VolumeModification lateMod = service.modifyVolume(REGION, late.getVolumeId(), 16, null, null, null,
                null, false);

        assertEquals(Set.of(early.getVolumeId()), modified("start-time", responseTime(earlyMod.getStartTime())));
        assertEquals(Set.of(late.getVolumeId()), modified("start-time", responseTime(lateMod.getStartTime())));
        assertEquals(Set.of(late.getVolumeId()), modified("start-time", "2026-01-01T01:*"));
        assertEquals(Set.of(), modified("start-time", "2026-01-01T02:*"));
    }

    @Test
    void targetMultiAttachEnabledFilterReturnsOnlyModificationsThatSetItToTheValue() {
        Volume enabled = service.createVolume(REGION, ZONE_A, "io2", 8, false, 3000, null, null, List.of());
        service.modifyVolume(REGION, enabled.getVolumeId(), null, null, null, null, true, false);
        Volume disabled = service.createVolume(REGION, ZONE_A, "io2", 8, false, 3000, null, null, List.of());
        service.modifyVolume(REGION, disabled.getVolumeId(), null, null, null, null, true, false);
        service.modifyVolume(REGION, disabled.getVolumeId(), null, null, null, null, false, false);
        Volume unchanged = volume(ZONE_A, 8);
        service.modifyVolume(REGION, unchanged.getVolumeId(), 16, null, null, null, null, false);

        assertEquals(Set.of(enabled.getVolumeId()), modified("targetMultiAttachEnabled", "true"));
        assertEquals(Set.of(disabled.getVolumeId()), modified("targetMultiAttachEnabled", "false"));
    }

    @Test
    void originalMultiAttachEnabledFilterReturnsOnlyModificationsThatStartedFromTheValue() {
        Volume enabled = service.createVolume(REGION, ZONE_A, "io2", 8, false, 3000, null, null, List.of());
        service.modifyVolume(REGION, enabled.getVolumeId(), null, null, null, null, true, false);
        Volume disabled = service.createVolume(REGION, ZONE_A, "io2", 8, false, 3000, null, null, List.of());
        service.modifyVolume(REGION, disabled.getVolumeId(), null, null, null, null, true, false);
        service.modifyVolume(REGION, disabled.getVolumeId(), null, null, null, null, false, false);

        assertEquals(Set.of(disabled.getVolumeId()), modified("originalMultiAttachEnabled", "true"));
        assertEquals(Set.of(), modified("originalMultiAttachEnabled", "false"));
    }

    private Volume volume(String zone, int size) {
        return service.createVolume(REGION, zone, "gp3", size, false, 0, null, null, List.of());
    }

    private Instance runningInstance() {
        Instance instance = service.runInstances(REGION, "ami-1234567890abcdef0", "t3.micro",
                1, 1, null, List.of(), null, null, List.of(), null, null).getInstances().getFirst();
        instance.setState(InstanceState.running());
        return instance;
    }

    private Set<String> described(String filterName, String value) {
        return service.describeVolumes(REGION, List.of(), Map.of(filterName, List.of(value))).stream()
                .map(Volume::getVolumeId).collect(Collectors.toSet());
    }

    private Set<String> modified(String filterName, String value) {
        return service.describeVolumesModifications(REGION, List.of(), Map.of(filterName, List.of(value))).stream()
                .map(VolumeModification::getVolumeId).collect(Collectors.toSet());
    }

    private static String responseTime(Instant instant) {
        return RESPONSE_TIME.format(instant);
    }
}
