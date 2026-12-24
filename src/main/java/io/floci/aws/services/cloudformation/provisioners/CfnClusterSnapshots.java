package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * What the RDS-family types that take a snapshot of a cluster before they delete it have in common: the name the
 * snapshot gets, and the request that takes it.
 */
final class CfnClusterSnapshots {

    /** The 63 characters a cluster snapshot's id may have, less the number a retry puts after it. */
    private static final int NAME_MAX = 60;
    private static final String CLUSTER_ID_PREFIX = "cluster-";

    private CfnClusterSnapshots() {
    }

    /**
     * The name of the snapshot a cluster about to be deleted gets ({@link CfnFinalSnapshots.Numbered#next}), or null
     * when the cluster is already gone and has no data left. It is made of the cluster's name and its resource id, so
     * that a retry after a failed delete finds the snapshot of that, and a later cluster of the same name gets its own.
     * A name too long for the snapshot's id is cut, which leaves the resource id to tell two clusters apart.
     *
     * @param clusterId  the cluster's identifier
     * @param resourceId reads the cluster's resource id; fails with {@code DBClusterNotFoundFault} for a cluster that
     *                   is gone
     */
    static String nameOf(String clusterId, Supplier<String> resourceId) {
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
        String stem = clusterId.length() + 1 + suffix.length() > NAME_MAX
                ? clusterId.substring(0, Math.max(1, NAME_MAX - 1 - suffix.length())) : clusterId;
        while (stem.length() > 1 && stem.endsWith("-")) {
            stem = stem.substring(0, stem.length() - 1);
        }
        return stem + "-" + suffix;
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
