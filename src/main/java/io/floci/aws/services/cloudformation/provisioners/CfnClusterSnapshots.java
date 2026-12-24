package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * What the cluster types that take a snapshot of a cluster before they delete it have in common: the id the snapshot
 * gets, and what a retry does with one a failed delete already took.
 */
final class CfnClusterSnapshots {

    private static final Logger LOG = Logger.getLogger(CfnClusterSnapshots.class);
    private static final int ID_MAX = 63;
    private static final String CLUSTER_ID_PREFIX = "cluster-";

    private CfnClusterSnapshots() {
    }

    /**
     * The id of the snapshot a cluster about to be deleted gets, or null when the cluster is already gone and has no
     * data left. It is named after the cluster and its resource id, so that a retry after a failed delete finds its
     * snapshot taken, and a later cluster of the same name gets its own. A name too long for the snapshot's id is cut,
     * which leaves the resource id to tell two clusters apart.
     *
     * @param clusterId  the cluster's identifier
     * @param resourceId reads the cluster's resource id; fails with {@code DBClusterNotFoundFault} for a cluster that
     *                   is gone
     */
    static String idOf(String clusterId, Supplier<String> resourceId) {
        String found;
        try {
            found = resourceId.get();
        } catch (AwsException notFound) {
            if (!"DBClusterNotFoundFault".equals(notFound.getErrorCode())) {
                throw notFound;
            }
            return null;
        }
        String suffix = "replaced";
        if (found != null) {
            suffix = (found.startsWith(CLUSTER_ID_PREFIX) ? found.substring(CLUSTER_ID_PREFIX.length()) : found)
                    .toLowerCase(Locale.ROOT);
        }
        String stem = clusterId.length() + 1 + suffix.length() > ID_MAX
                ? clusterId.substring(0, Math.max(1, ID_MAX - 1 - suffix.length())) : clusterId;
        while (stem.length() > 1 && stem.endsWith("-")) {
            stem = stem.substring(0, stem.length() - 1);
        }
        return stem + "-" + suffix;
    }

    /**
     * Runs {@code create}, which takes the snapshot. A snapshot that is already there is kept only while the cluster
     * is being deleted ({@code deleting}), which is when the delete that took it has gone past its checks. Otherwise
     * the delete failed and the cluster went on running, so the snapshot predates what was written since:
     * {@code discardOld} removes it and {@code create} takes a fresh one. Any failure propagates, so that the cluster
     * is not deleted without a snapshot of its current data.
     */
    static void take(String kind, String clusterId, String snapshotId, Runnable create, BooleanSupplier deleting,
                     Runnable discardOld) {
        try {
            create.run();
        } catch (AwsException failure) {
            if (!"DBClusterSnapshotAlreadyExistsFault".equals(failure.getErrorCode())) {
                throw failure;
            }
            if (deleting.getAsBoolean()) {
                LOG.debugv("Snapshot {0} of {1} cluster {2} is already taken", snapshotId, kind, clusterId);
                return;
            }
            LOG.debugv("Snapshot {0} of {1} cluster {2} predates its data, taking it again", snapshotId, kind,
                    clusterId);
            discardOld.run();
            create.run();
        }
    }

    /**
     * The request that takes the snapshot of an RDS-family cluster, by its action, for the check of whether the caller
     * may: the engines share the {@code rds} actions.
     */
    static Map<String, JsonNode> request(String clusterId, String snapshotId) {
        return Map.of("rds:CreateDBClusterSnapshot", JsonNodeFactory.instance.objectNode()
                .put("DBClusterIdentifier", clusterId).put("DBClusterSnapshotIdentifier", snapshotId));
    }
}
