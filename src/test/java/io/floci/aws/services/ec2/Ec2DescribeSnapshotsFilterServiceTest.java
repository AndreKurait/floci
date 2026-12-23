package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The DescribeSnapshots filters whose names the service accepts, each answered from what the snapshot stores or, where
 * Floci has only one possible value, from that value: a filter that does not match a snapshot must leave it out, not
 * return every snapshot. The names are those of the Filter.N list in the
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeSnapshots.html">DescribeSnapshots</a>
 * API reference page.
 */
class Ec2DescribeSnapshotsFilterServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ZONE = "us-east-1a";
    // A value that no snapshot has for any filter.
    private static final String NO_SUCH_VALUE = "floci-no-such-value";
    // The shape the responses write a timestamp in, which a filter value is compared with.
    private static final DateTimeFormatter RESPONSE_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final MutableClock clock = new MutableClock();
    private final Ec2Service service = mockModeService(clock);

    @Test
    void encryptedFilterSeparatesEncryptedSnapshotsFromTheRest() {
        Snapshot encrypted = snapshotOf(volume(true));
        Snapshot plain = snapshotOf(volume(false));

        assertEquals(Set.of(encrypted.getSnapshotId()), described("encrypted", "true"));
        assertEquals(Set.of(plain.getSnapshotId()), described("encrypted", "false"));
    }

    @Test
    void startTimeFilterReturnsOnlySnapshotsStartedAtThatTime() {
        Volume volume = volume(false);
        Snapshot early = snapshotOf(volume);
        clock.advance(Duration.ofHours(1));
        Snapshot late = snapshotOf(volume);

        assertEquals(Set.of(early.getSnapshotId()), described("start-time", responseTime(early.getStartTime())));
        assertEquals(Set.of(late.getSnapshotId()), described("start-time", responseTime(late.getStartTime())));
        assertEquals(Set.of(late.getSnapshotId()), described("start-time", "2026-01-01T01:*"));
        assertEquals(Set.of(), described("start-time", "2026-01-01T02:*"));
    }

    @Test
    void storageTierFilterMatchesTheStandardTierOnlyBecauseNoSnapshotIsArchived() {
        Snapshot one = snapshotOf(volume(false));
        Snapshot two = snapshotOf(volume(true));

        assertEquals(Set.of(one.getSnapshotId(), two.getSnapshotId()), described("storage-tier", "standard"));
        assertEquals(Set.of(), described("storage-tier", "archive"));
    }

    @Test
    void transferTypeFilterMatchesStandardOnlyBecauseNoSnapshotIsTimeBased() {
        Snapshot one = snapshotOf(volume(false));
        Snapshot two = snapshotOf(volume(true));

        assertEquals(Set.of(one.getSnapshotId(), two.getSnapshotId()), described("transfer-type", "standard"));
        assertEquals(Set.of(), described("transfer-type", "time-based"));
    }

    @Test
    void ownerAliasFilterMatchesNoSnapshotBecauseEveryOneBelongsToTheCallersAccount() {
        snapshotOf(volume(false));
        snapshotOf(volume(true));

        assertEquals(Set.of(), described("owner-alias", "amazon"));
        assertEquals(Set.of(), described("owner-alias", "*"));
    }

    @Test
    void tagFiltersReturnOnlySnapshotsWithTheTag() {
        Volume volume = volume(false);
        Snapshot tagged = service.createSnapshot(REGION, volume.getVolumeId(), "tagged",
                List.of(new Tag("Name", "nightly")), false);
        snapshotOf(volume);

        assertEquals(Set.of(tagged.getSnapshotId()), described("tag:Name", "nightly"));
        assertEquals(Set.of(), described("tag:Name", "weekly"));
        assertEquals(Set.of(), described("tag:Team", "nightly"));
        assertEquals(Set.of(tagged.getSnapshotId()), described("tag-key", "Name"));
        assertEquals(Set.of(), described("tag-key", "Team"));
        assertEquals(Set.of(tagged.getSnapshotId()), described("tag-value", "night*"));
        assertEquals(Set.of(), described("tag-value", "weekly"));
    }

    @Test
    void noAcceptedFilterNameMatchesEverySnapshot() {
        Volume volume = volume(true);
        service.createSnapshot(REGION, volume.getVolumeId(), "first", List.of(new Tag("Name", "nightly")), false);
        snapshotOf(volume);
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_SNAPSHOTS_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingEverything = new ArrayList<>();
        for (String name : names) {
            if (described(name, NO_SUCH_VALUE).size() == 2) {
                matchingEverything.add(name);
            }
        }

        assertEquals(List.of(), matchingEverything);
    }

    @Test
    void aFilterWithoutValuesMatchesNoSnapshotWhateverItsName() {
        Volume volume = volume(true);
        service.createSnapshot(REGION, volume.getVolumeId(), "first", List.of(new Tag("Name", "nightly")), false);
        snapshotOf(volume);
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_SNAPSHOTS_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingSome = new ArrayList<>();
        for (String name : names) {
            if (!describedWithValues(name, List.of()).isEmpty() || !describedWithValues(name, null).isEmpty()) {
                matchingSome.add(name);
            }
        }

        assertEquals(List.of(), matchingSome);
    }

    private Volume volume(boolean encrypted) {
        return service.createVolume(REGION, ZONE, "gp3", 8, encrypted, 0, null, null, List.of());
    }

    private Snapshot snapshotOf(Volume volume) {
        return service.createSnapshot(REGION, volume.getVolumeId(), "backup", List.of(), false);
    }

    private Set<String> described(String filterName, String value) {
        return describedWithValues(filterName, List.of(value));
    }

    private Set<String> describedWithValues(String filterName, List<String> values) {
        List<Map.Entry<String, List<String>>> filters = List.of(new SimpleEntry<>(filterName, values));
        return service.describeSnapshots(REGION, List.of(), List.of(), filters).stream()
                .map(Snapshot::getSnapshotId).collect(Collectors.toSet());
    }

    private static String responseTime(Instant instant) {
        return RESPONSE_TIME.format(instant);
    }
}
