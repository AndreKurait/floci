package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.Nodegroup;
import io.floci.aws.services.eks.model.Update;
import io.floci.aws.services.eks.model.UpgradePolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EksClusterVersionsTest {

    private static final Instant NOW = Instant.parse("2026-10-01T00:00:00Z");

    @ParameterizedTest
    @CsvSource({"1.35, 1.35", "1.35, 1.37", "1.35, 1.33", "1.28, 1.27", "1.35, two", "1.35, 1.36.1", "1.35, 2.36",
            "1.35, 1.99999999999"})
    void aClusterMovesByOneMinorVersionAlone(String from, String to) {
        // Catches: an update that skips a minor version, stays, or leaves the versions Floci has.
        AwsException refused = assertThrows(AwsException.class, () -> update(cluster(from), to, true, List.of(),
                Optional.of(changed("VersionUpdate", Duration.ZERO))));
        assertEquals("InvalidParameterException", refused.getErrorCode());
    }

    @Test
    void anUpgradeWaitsForEveryNodeGroup() {
        // Catches: a cluster upgraded past a node group that is not on its version, with force or without.
        assertEquals("VersionUpdate", update(cluster("1.35"), "1.36", false, List.of(group("a", "1.35")),
                Optional.empty()));
        for (boolean force : new boolean[] {false, true}) {
            assertRefused("InvalidRequestException", cluster("1.35"), "1.36", force,
                    List.of(group("a", "1.35"), group("b", "1.34")), Optional.empty());
        }
    }

    @Test
    void aRollbackNeedsAnUpgradeOfTheLastSevenDays() {
        // Catches: a cluster rolled back from the version it was created with, twice in a row, or after the window.
        Duration week = Duration.ofDays(7);
        assertEquals("VersionRollback", update(cluster("1.36"), "1.35", false, List.of(group("a", "1.35")),
                Optional.of(changed("VersionUpdate", week))));
        for (Optional<Update> last : List.of(Optional.<Update>empty(),
                Optional.of(changed("VersionRollback", Duration.ZERO)),
                Optional.of(changed("VersionUpdate", week.plusSeconds(1))))) {
            assertRefused("InvalidRequestException", cluster("1.36"), "1.35", true, List.of(), last);
        }
    }

    @Test
    void aRollbackPassesOverANewerNodeGroupWithForceAlone() {
        // Catches: node groups left newer than their cluster by a request that doesn't ask for it.
        Optional<Update> last = Optional.of(changed("VersionUpdate", Duration.ZERO));
        List<Nodegroup> groups = List.of(group("a", "1.36"));
        assertRefused("InvalidStateException", cluster("1.36"), "1.35", false, groups, last);
        assertEquals("VersionRollback", update(cluster("1.36"), "1.35", true, groups, last));
    }

    @Test
    void aRollbackToExtendedSupportNeedsThePolicyThatAllowsIt() {
        // Catches: a cluster whose policy is standard support that is rolled back out of it.
        Optional<Update> last = Optional.of(changed("VersionUpdate", Duration.ZERO));
        Cluster cluster = cluster("1.33");
        cluster.setUpgradePolicy(new UpgradePolicy("STANDARD"));
        assertRefused("InvalidRequestException", cluster, "1.32", true, List.of(), last);
        cluster.setUpgradePolicy(new UpgradePolicy("EXTENDED"));
        assertEquals("VersionRollback", update(cluster, "1.32", false, List.of(), last));
    }

    private static void assertRefused(String code, Cluster cluster, String version, boolean force,
                                      List<Nodegroup> groups, Optional<Update> last) {
        assertEquals(code, assertThrows(AwsException.class, () -> update(cluster, version, force, groups, last))
                .getErrorCode());
    }

    private static String update(Cluster cluster, String version, boolean force, List<Nodegroup> groups,
                                 Optional<Update> last) {
        return EksClusterVersions.requireUpdate(cluster, version, force, groups, last, NOW);
    }

    private static Cluster cluster(String version) {
        Cluster cluster = new Cluster();
        cluster.setName("prod");
        cluster.setVersion(version);
        return cluster;
    }

    private static Nodegroup group(String name, String version) {
        Nodegroup group = new Nodegroup();
        group.setNodegroupName(name);
        group.setVersion(version);
        return group;
    }

    private static Update changed(String type, Duration ago) {
        return new Update("u-1", "Successful", type, List.of(), NOW.minus(ago).getEpochSecond(), List.of());
    }
}
