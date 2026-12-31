package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.Nodegroup;
import io.floci.aws.services.eks.model.Update;
import io.floci.aws.services.eks.model.UpgradePolicy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Matcher;

/**
 * Which Kubernetes version UpdateClusterVersion moves a cluster to, from EKS's API reference and the user guide's
 * pages on updating a cluster and rolling it back: up by one minor version, with every node group on the cluster's
 * version, or back by one within seven days of the upgrade.
 */
final class EksClusterVersions {

    static final String UPGRADE = "VersionUpdate";
    static final String ROLLBACK = "VersionRollback";

    private static final Duration ROLLBACK_WINDOW = Duration.ofDays(7);
    /** More digits than any minor version has, and few enough for an int. */
    private static final int MAX_MINOR_DIGITS = 3;

    private EksClusterVersions() {
    }

    /** The minor version of a Kubernetes version EKS names, such as 31 for 1.31; -1 for anything else. */
    static int minor(String version) {
        Matcher matcher = EksService.K8S_VERSION_PATTERN.matcher(version == null ? "" : version);
        return matcher.matches() && matcher.group(1).length() <= MAX_MINOR_DIGITS
                ? Integer.parseInt(matcher.group(1)) : -1;
    }

    /**
     * The type of the update that moves {@code cluster} to {@code version}, or the error EKS answers. {@code force}
     * passes over what EKS reports as a cluster insight, of which Floci checks one: a rollback's node groups.
     *
     * @param lastChange the cluster's newest update of its version, if it had one
     */
    static String requireUpdate(Cluster cluster, String version, boolean force, List<Nodegroup> nodeGroups,
                                Optional<Update> lastChange, Instant now) {
        int current = minor(cluster.getVersion());
        int requested = minor(version);
        if (requested < 0) {
            throw invalidParameter("The specified parameter version is not valid: " + version);
        }
        if (requested < EksService.MIN_SUPPORTED_K8S_MINOR || Math.abs(requested - current) != 1) {
            throw invalidParameter("Unsupported Kubernetes minor version update from " + cluster.getVersion() + " to "
                    + version);
        }
        if (requested > current) {
            List<String> behind = names(nodeGroups, group -> !cluster.getVersion().equals(group.getVersion()));
            if (!behind.isEmpty()) {
                throw invalidRequest("Nodegroup(s) " + behind + " must be updated to the cluster's Kubernetes version, "
                        + cluster.getVersion() + ", before the cluster is updated");
            }
            return UPGRADE;
        }
        requireRollback(cluster, version, lastChange, now);
        List<String> ahead = names(nodeGroups, group -> minor(group.getVersion()) > requested);
        if (!force && !ahead.isEmpty()) {
            throw new AwsException("InvalidStateException", "Nodegroup(s) " + ahead + " run a newer Kubernetes version "
                    + "than " + version + ". Roll them back first, or use force to roll back the cluster anyway", 400);
        }
        return ROLLBACK;
    }

    private static void requireRollback(Cluster cluster, String version, Optional<Update> lastChange, Instant now) {
        String refused = "Cluster " + cluster.getName() + " can't be rolled back from Kubernetes version "
                + cluster.getVersion() + " to " + version + ": ";
        if (lastChange.isEmpty() || !UPGRADE.equals(lastChange.get().type())) {
            throw invalidRequest(refused + "it was not upgraded from it");
        }
        if (now.toEpochMilli() / 1000.0 - lastChange.get().createdAt() > ROLLBACK_WINDOW.toSeconds()) {
            throw invalidRequest(refused + "it was upgraded more than " + ROLLBACK_WINDOW.toDays() + " days ago");
        }
        UpgradePolicy policy = cluster.getUpgradePolicy();
        if (policy != null && UpgradePolicy.STANDARD.equals(policy.supportType())
                && !EksVersionCalendar.inStandardSupport(version, now)) {
            throw invalidRequest(refused + "that version is in extended support, which the cluster's upgrade policy "
                    + "does not allow");
        }
    }

    private static List<String> names(List<Nodegroup> nodeGroups, Predicate<Nodegroup> matching) {
        return nodeGroups.stream().filter(matching).map(Nodegroup::getNodegroupName).sorted().toList();
    }

    private static AwsException invalidParameter(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }

    private static AwsException invalidRequest(String message) {
        return new AwsException("InvalidRequestException", message, 400);
    }
}
