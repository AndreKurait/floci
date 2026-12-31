package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsException;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.floci.aws.core.common.Strings.blankToNull;

/**
 * Settings of a provisioned cluster that Floci stores and reports without acting on them: encryption, the
 * maintenance window and track, version upgrades, enhanced VPC routing, the Availability Zone and its
 * relocation, the number of nodes and the engine version. A null member was not given and leaves the cluster's
 * value as it is. The cluster type is weighed against the number of nodes and kept nowhere, as Redshift does not
 * report it.
 */
public record RedshiftClusterSettings(Boolean encrypted, String kmsKeyId, String preferredMaintenanceWindow,
                                      Boolean allowVersionUpgrade, Boolean enhancedVpcRouting,
                                      String availabilityZone, Boolean availabilityZoneRelocation,
                                      String maintenanceTrackName, String clusterType, Integer numberOfNodes,
                                      String clusterVersion) {

    private static final String DAY = "(mon|tue|wed|thu|fri|sat|sun)";
    private static final String TIME = "([01][0-9]|2[0-3]):([0-5][0-9])";
    private static final Pattern WINDOW = Pattern.compile(DAY + ":" + TIME + "-" + DAY + ":" + TIME,
            Pattern.CASE_INSENSITIVE);
    private static final String DAYS = "montuewedthufrisatsun";
    private static final int MINUTES_PER_DAY = 24 * 60;
    private static final int MINUTES_PER_WEEK = 7 * MINUTES_PER_DAY;
    private static final int MINIMUM_WINDOW_MINUTES = 30;

    public RedshiftClusterSettings {
        kmsKeyId = blankToNull(kmsKeyId);
        preferredMaintenanceWindow = blankToNull(preferredMaintenanceWindow);
        availabilityZone = blankToNull(availabilityZone);
        maintenanceTrackName = blankToNull(maintenanceTrackName);
        clusterType = blankToNull(clusterType);
        clusterVersion = blankToNull(clusterVersion);
        if (preferredMaintenanceWindow != null) {
            preferredMaintenanceWindow = normalizedWindow(preferredMaintenanceWindow);
        }
        if (maintenanceTrackName != null
                && !RedshiftClusterCatalog.MAINTENANCE_TRACKS.contains(maintenanceTrackName)) {
            throw new AwsException("InvalidClusterTrack",
                    "Invalid cluster track: " + maintenanceTrackName + ".", 400);
        }
        if (clusterType != null) {
            requireNodesFor(clusterType, numberOfNodes);
        } else {
            requireANode(numberOfNodes);
        }
        if (kmsKeyId != null) {
            if (Boolean.FALSE.equals(encrypted)) {
                throw new AwsException("InvalidParameterCombination",
                        "KmsKeyId can only be set on an encrypted cluster.", 400);
            }
            encrypted = Boolean.TRUE;
        }
    }

    /** True when no setting was given. */
    public boolean isEmpty() {
        return encrypted == null && kmsKeyId == null && preferredMaintenanceWindow == null
                && allowVersionUpgrade == null && enhancedVpcRouting == null && availabilityZone == null
                && availabilityZoneRelocation == null && maintenanceTrackName == null && numberOfNodes == null
                && clusterVersion == null;
    }

    /**
     * The number of nodes that {@code clusterType} and {@code numberOfNodes} give a cluster of {@code currentNodes};
     * null leaves it as it is. A cluster that is multi-node already keeps its nodes when no number is given.
     */
    static Integer nodesToModify(String clusterType, Integer numberOfNodes, int currentNodes) {
        if (RedshiftClusterCatalog.MULTI_NODE.equals(clusterType) && numberOfNodes == null && currentNodes > 1) {
            return null;
        }
        requireNodesFor(clusterType, numberOfNodes);
        return RedshiftClusterCatalog.SINGLE_NODE.equals(clusterType) ? Integer.valueOf(1) : numberOfNodes;
    }

    /** A node count that is given is at least one. */
    static void requireANode(Integer numberOfNodes) {
        if (numberOfNodes != null && numberOfNodes < 1) {
            throw new AwsException("InvalidParameterValue", "Number of nodes must be at least 1.", 400);
        }
    }

    private static void requireNodesFor(String clusterType, Integer numberOfNodes) {
        switch (clusterType) {
            case RedshiftClusterCatalog.SINGLE_NODE -> {
                if (numberOfNodes != null && numberOfNodes != 1) {
                    throw new AwsException("InvalidParameterValue",
                            "Number of nodes must be 1 or not be supplied for cluster type single-node.", 400);
                }
            }
            case RedshiftClusterCatalog.MULTI_NODE -> {
                if (numberOfNodes == null) {
                    throw new AwsException("InvalidParameterValue", "Number of nodes must be supplied for cluster "
                            + "type multi-node and must be greater than or equal to 2.", 400);
                }
                if (numberOfNodes < 2) {
                    throw new AwsException("InvalidParameterValue", "Number of nodes for cluster type multi-node "
                            + "must be greater than or equal to 2.", 400);
                }
            }
            default -> throw new AwsException("InvalidParameterValue",
                    "Invalid cluster type. Cluster type can be one of multi-node or single-node", 400);
        }
    }

    private static String normalizedWindow(String window) {
        Matcher matcher = WINDOW.matcher(window);
        if (!matcher.matches()) {
            throw invalidWindow();
        }
        int start = minuteOfWeek(matcher.group(1), matcher.group(2), matcher.group(3));
        int end = minuteOfWeek(matcher.group(4), matcher.group(5), matcher.group(6));
        int length = Math.floorMod(end - start, MINUTES_PER_WEEK);
        if (length < MINIMUM_WINDOW_MINUTES) {
            throw new AwsException("InvalidParameterValue",
                    "The maintenance window must be at least 30 minutes.", 400);
        }
        return window.toLowerCase(Locale.ROOT);
    }

    private static int minuteOfWeek(String day, String hour, String minute) {
        int dayIndex = DAYS.indexOf(day.toLowerCase(Locale.ROOT)) / 3;
        return dayIndex * MINUTES_PER_DAY + Integer.parseInt(hour) * 60 + Integer.parseInt(minute);
    }

    private static AwsException invalidWindow() {
        return new AwsException("InvalidParameterValue",
                "PreferredMaintenanceWindow must be in the format ddd:hh24:mi-ddd:hh24:mi.", 400);
    }
}
