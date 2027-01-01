package io.floci.aws.services.elasticache.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.BackupWindows;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The encryption, snapshot, maintenance and, on modify, parameter group settings of a replication group as a
 * request carries them: a null member is one the request left out, the AWS default on create and unchanged on modify.
 * A blank {@code notificationTopicArn} on modify clears the topic.
 */
@RegisterForReflection
public record ReplicationGroupSettings(Boolean atRestEncryptionEnabled,
                                       String kmsKeyId,
                                       Integer snapshotRetentionLimit,
                                       String snapshotWindow,
                                       String transitEncryptionMode,
                                       Boolean transitEncryptionEnabled,
                                       Boolean autoMinorVersionUpgrade,
                                       String preferredMaintenanceWindow,
                                       String notificationTopicArn,
                                       String ipDiscovery,
                                       String networkType,
                                       @JsonInclude(JsonInclude.Include.NON_NULL) ParameterGroupChange parameterGroup) {

    public ReplicationGroupSettings(Boolean atRestEncryptionEnabled, String kmsKeyId,
                                    Integer snapshotRetentionLimit, String snapshotWindow,
                                    String transitEncryptionMode, Boolean transitEncryptionEnabled) {
        this(atRestEncryptionEnabled, kmsKeyId, snapshotRetentionLimit, snapshotWindow, transitEncryptionMode,
                transitEncryptionEnabled, null, null, null, null, null, null);
    }

    public ReplicationGroupSettings(Boolean atRestEncryptionEnabled, String kmsKeyId,
                                    Integer snapshotRetentionLimit, String snapshotWindow,
                                    String transitEncryptionMode, Boolean transitEncryptionEnabled,
                                    Boolean autoMinorVersionUpgrade, String preferredMaintenanceWindow,
                                    String notificationTopicArn, String ipDiscovery, String networkType) {
        this(atRestEncryptionEnabled, kmsKeyId, snapshotRetentionLimit, snapshotWindow, transitEncryptionMode,
                transitEncryptionEnabled, autoMinorVersionUpgrade, preferredMaintenanceWindow, notificationTopicArn,
                ipDiscovery, networkType, null);
    }

    public ReplicationGroupSettings(Boolean atRestEncryptionEnabled, String kmsKeyId,
                                    Integer snapshotRetentionLimit, String snapshotWindow, String transitEncryptionMode) {
        this(atRestEncryptionEnabled, kmsKeyId, snapshotRetentionLimit, snapshotWindow, transitEncryptionMode, null);
    }

    public ReplicationGroupSettings(Boolean atRestEncryptionEnabled, String kmsKeyId,
                                    Integer snapshotRetentionLimit, String snapshotWindow) {
        this(atRestEncryptionEnabled, kmsKeyId, snapshotRetentionLimit, snapshotWindow, null);
    }

    private static final Pattern TIME = Pattern.compile("^([01]\\d|2[0-3]):([0-5]\\d)$");
    private static final int MINUTES_PER_DAY = 24 * 60;
    private static final int MINIMUM_WINDOW_MINUTES = 60;
    private static final List<String> IP_DISCOVERY_VALUES = List.of("ipv4", "ipv6");
    private static final List<String> NETWORK_TYPE_VALUES = List.of("ipv4", "ipv6", "dual_stack");

    /** Where AWS picks a random one-hour window, Floci picks this. */
    public static final String DEFAULT_SNAPSHOT_WINDOW = "00:00-01:00";

    public static ReplicationGroupSettings defaults() {
        return new ReplicationGroupSettings(null, null, null, null);
    }

    public static ReplicationGroupSettings unchanged() {
        return defaults();
    }

    /** The checks a live account applies to these parameters, with its wording. */
    public void validate() {
        if (transitEncryptionMode != null && !"preferred".equals(transitEncryptionMode)
                && !"required".equals(transitEncryptionMode)) {
            throw new AwsException("InvalidParameterValue", "TransitEncryptionMode must be preferred or required.", 400);
        }
        // an omitted AtRestEncryptionEnabled is false on a live account, and refused the same way
        if (kmsKeyId != null && !kmsKeyId.isBlank() && !Boolean.TRUE.equals(atRestEncryptionEnabled)) {
            throw new AwsException("InvalidParameterCombination",
                    "Please enable encryption at rest to use Customer Managed CMK", 400);
        }
        if (snapshotRetentionLimit != null && (snapshotRetentionLimit < 0 || snapshotRetentionLimit > 35)) {
            throw new AwsException("InvalidParameterValue", "Invalid snapshot retention limit: "
                    + snapshotRetentionLimit + ". Retention limit must be between 0 and 35.", 400);
        }
        if (snapshotWindow != null) {
            parseWindow(snapshotWindow);
        }
        if (preferredMaintenanceWindow != null && !preferredMaintenanceWindow.isBlank()) {
            BackupWindows.parseMaintenanceWindow(preferredMaintenanceWindow);
        }
        requireNotificationTopicArn(notificationTopicArn);
        requireOneOf("IpDiscovery", ipDiscovery, IP_DISCOVERY_VALUES);
        requireOneOf("NetworkType", networkType, NETWORK_TYPE_VALUES);
    }

    /** A topic, when one is named, is an SNS topic ARN: the one check every action that takes it shares. */
    public static void requireNotificationTopicArn(String notificationTopicArn) {
        if (notificationTopicArn != null && !notificationTopicArn.isBlank()
                && !AwsArnUtils.isArnFor(notificationTopicArn, "sns")) {
            throw new AwsException("InvalidParameterValue",
                    "Invalid NotificationTopicArn: " + notificationTopicArn + ".", 400);
        }
    }

    private static void requireOneOf(String name, String value, List<String> allowed) {
        if (value != null && !allowed.contains(value)) {
            throw new AwsException("InvalidParameterValue", "Invalid " + name + " " + value
                    + ". Valid values are " + String.join(", ", allowed) + ".", 400);
        }
    }

    private static void parseWindow(String window) {
        String[] parts = window.split("-", -1);
        if (parts.length != 2) {
            throw invalidWindow(window);
        }
        int start = minuteOfDay(parts[0], window);
        int end = minuteOfDay(parts[1], window);
        // an end before the start wraps midnight; an end equal to the start is an empty window,
        // which a live account refuses as shorter than an hour, not a full day
        if (end < start) {
            end += MINUTES_PER_DAY;
        }
        if (end - start < MINIMUM_WINDOW_MINUTES) {
            throw new AwsException("InvalidParameterValue",
                    "Snapshot window must be at least " + MINIMUM_WINDOW_MINUTES + " minutes.", 400);
        }
    }

    private static int minuteOfDay(String time, String window) {
        Matcher m = TIME.matcher(time);
        if (!m.matches()) {
            throw invalidWindow(window);
        }
        return Integer.parseInt(m.group(1)) * 60 + Integer.parseInt(m.group(2));
    }

    private static AwsException invalidWindow(String window) {
        return new AwsException("InvalidParameterValue", "Invalid backup window format. Should be "
                + "specified as a range hh24:mi-hh24:mi (24H Clock UTC). Example: 03:15-08:15", 400);
    }

    public ReplicationGroupSettings withKmsKeyId(String resolvedKmsKeyId) {
        return new ReplicationGroupSettings(atRestEncryptionEnabled, resolvedKmsKeyId,
                snapshotRetentionLimit, snapshotWindow, transitEncryptionMode, transitEncryptionEnabled,
                autoMinorVersionUpgrade, preferredMaintenanceWindow, notificationTopicArn, ipDiscovery, networkType,
                parameterGroup);
    }

    public void validateTransitEncryption(boolean enabled) {
        if (transitEncryptionMode != null && !enabled) {
            throw new AwsException("InvalidParameterCombination",
                    "TransitEncryptionMode requires transit encryption to be enabled.", 400);
        }
    }

    public void applyTo(ReplicationGroup group) {
        if (transitEncryptionEnabled != null) {
            group.setTransitEncryptionEnabled(transitEncryptionEnabled);
        }
        if (transitEncryptionMode != null) {
            group.setTransitEncryptionMode(transitEncryptionMode);
        }
        if (atRestEncryptionEnabled != null) {
            group.setAtRestEncryptionEnabled(atRestEncryptionEnabled);
        }
        if (kmsKeyId != null && !kmsKeyId.isBlank()) {
            group.setKmsKeyId(kmsKeyId);
        }
        if (snapshotRetentionLimit != null) {
            group.setSnapshotRetentionLimit(snapshotRetentionLimit);
        }
        if (snapshotWindow != null && !snapshotWindow.isBlank()) {
            group.setSnapshotWindow(snapshotWindow);
        }
        if (autoMinorVersionUpgrade != null) {
            group.setAutoMinorVersionUpgrade(autoMinorVersionUpgrade);
        }
        if (preferredMaintenanceWindow != null && !preferredMaintenanceWindow.isBlank()) {
            group.setPreferredMaintenanceWindow(BackupWindows.lowerCase(preferredMaintenanceWindow));
        }
        if (notificationTopicArn != null) {
            group.setNotificationTopicArn(notificationTopicArn.isBlank() ? null : notificationTopicArn);
        }
        if (ipDiscovery != null) {
            group.setIpDiscovery(ipDiscovery);
        }
        if (networkType != null) {
            group.setNetworkType(networkType);
        }
        if (parameterGroup != null) {
            group.setCacheParameterGroupName(parameterGroup.name());
        }
    }
}
