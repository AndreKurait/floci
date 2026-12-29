package io.floci.aws.services.neptune.model;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.BackupWindows;
import io.floci.aws.core.common.RdsFamilyServerlessCapacity;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The settings of a Neptune cluster as a request carries them: a null member is one the request
 * left out, which means the AWS default on create and no change on modify.
 */
@RegisterForReflection
public record NeptuneClusterSettings(List<String> availabilityZones,
                                     Integer port,
                                     Integer backupRetentionPeriod,
                                     String preferredBackupWindow,
                                     String preferredMaintenanceWindow,
                                     String dbSubnetGroupName,
                                     String dbClusterParameterGroupName,
                                     List<String> vpcSecurityGroupIds,
                                     Boolean storageEncrypted,
                                     String kmsKeyId,
                                     String storageType,
                                     Boolean deletionProtection,
                                     Boolean copyTagsToSnapshot,
                                     List<String> enableLogTypes,
                                     List<String> disableLogTypes,
                                     String replicationSourceIdentifier,
                                     Double serverlessV2MinCapacity,
                                     Double serverlessV2MaxCapacity,
                                     String networkType) {

    public static final Set<String> STORAGE_TYPES = Set.of("standard", "iopt1");
    public static final Set<String> LOG_TYPES = Set.of("audit", "slowquery");
    private static final Set<String> NETWORK_TYPES = Set.of("IPV4", "DUAL");
    /** The NCUs a live account names as the range of a cluster. */
    private static final double LOWEST_SERVERLESS_CAPACITY = 0;
    private static final double HIGHEST_SERVERLESS_CAPACITY = 128;

    /** Settings that leave the network type as it is. */
    public NeptuneClusterSettings(List<String> availabilityZones, Integer port, Integer backupRetentionPeriod,
                                  String preferredBackupWindow, String preferredMaintenanceWindow,
                                  String dbSubnetGroupName, String dbClusterParameterGroupName,
                                  List<String> vpcSecurityGroupIds, Boolean storageEncrypted, String kmsKeyId,
                                  String storageType, Boolean deletionProtection, Boolean copyTagsToSnapshot,
                                  List<String> enableLogTypes, List<String> disableLogTypes,
                                  String replicationSourceIdentifier, Double serverlessV2MinCapacity,
                                  Double serverlessV2MaxCapacity) {
        this(availabilityZones, port, backupRetentionPeriod, preferredBackupWindow, preferredMaintenanceWindow,
                dbSubnetGroupName, dbClusterParameterGroupName, vpcSecurityGroupIds, storageEncrypted, kmsKeyId,
                storageType, deletionProtection, copyTagsToSnapshot, enableLogTypes, disableLogTypes,
                replicationSourceIdentifier, serverlessV2MinCapacity, serverlessV2MaxCapacity, null);
    }

    public static NeptuneClusterSettings defaults() {
        return new NeptuneClusterSettings(null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
    }

    public static NeptuneClusterSettings unchanged() {
        return defaults();
    }

    public void validate() {
        if (kmsKeyId != null && !kmsKeyId.isBlank() && !Boolean.TRUE.equals(storageEncrypted)) {
            throw new AwsException("InvalidParameterCombination",
                    "You cannot specify KMS key for unencrypted clusters.", 400);
        }
        if (port != null && (port < 1150 || port > 65535)) {
            throw new AwsException("InvalidParameterValue",
                    "Invalid port: " + port + ". Port must be between 1150 and 65535.", 400);
        }
        if (backupRetentionPeriod != null && (backupRetentionPeriod < 1 || backupRetentionPeriod > 35)) {
            throw new AwsException("InvalidParameterValue", "Invalid backup retention period: "
                    + backupRetentionPeriod + ". Retention period must be between 1 and 35.", 400);
        }
        if (preferredBackupWindow != null) {
            BackupWindows.parseBackupWindow(preferredBackupWindow);
        }
        if (preferredMaintenanceWindow != null) {
            BackupWindows.parseMaintenanceWindow(preferredMaintenanceWindow);
        }
        if (storageType != null && !storageType.isBlank() && !STORAGE_TYPES.contains(storageType)) {
            throw new AwsException("InvalidParameterValue",
                    "Invalid storage type: " + storageType + ". Valid values are standard and iopt1.", 400);
        }
        if (networkType != null && !networkType.isBlank() && !NETWORK_TYPES.contains(networkType)) {
            throw new AwsException("InvalidParameterValue",
                    "Invalid network type: " + networkType + ". Valid values are IPV4 and DUAL.", 400);
        }
        requireKnownLogTypes(enableLogTypes);
        requireKnownLogTypes(disableLogTypes);
    }

    /** Refuses capacities the cluster cannot have, a null one being {@code current}'s; null for a new cluster. */
    public void requireCapacity(NeptuneCluster current) {
        if (serverlessV2MinCapacity == null && serverlessV2MaxCapacity == null) {
            return;
        }
        RdsFamilyServerlessCapacity.require(
                serverlessV2MinCapacity != null || current == null
                        ? serverlessV2MinCapacity : current.getServerlessV2MinCapacity(),
                serverlessV2MaxCapacity != null || current == null
                        ? serverlessV2MaxCapacity : current.getServerlessV2MaxCapacity(),
                LOWEST_SERVERLESS_CAPACITY, HIGHEST_SERVERLESS_CAPACITY);
    }

    /** The same settings for a cluster with this encryption and key. */
    public NeptuneClusterSettings encrypted(boolean encrypted, String keyId) {
        return new NeptuneClusterSettings(availabilityZones, port, backupRetentionPeriod, preferredBackupWindow,
                preferredMaintenanceWindow, dbSubnetGroupName, dbClusterParameterGroupName, vpcSecurityGroupIds,
                encrypted, keyId, storageType, deletionProtection, copyTagsToSnapshot, enableLogTypes,
                disableLogTypes, replicationSourceIdentifier, serverlessV2MinCapacity, serverlessV2MaxCapacity,
                networkType);
    }

    public NeptuneClusterSettings withNetworkType(String type) {
        return new NeptuneClusterSettings(availabilityZones, port, backupRetentionPeriod, preferredBackupWindow,
                preferredMaintenanceWindow, dbSubnetGroupName, dbClusterParameterGroupName, vpcSecurityGroupIds,
                storageEncrypted, kmsKeyId, storageType, deletionProtection, copyTagsToSnapshot, enableLogTypes,
                disableLogTypes, replicationSourceIdentifier, serverlessV2MinCapacity, serverlessV2MaxCapacity, type);
    }

    private static void requireKnownLogTypes(List<String> logTypes) {
        if (logTypes == null) {
            return;
        }
        for (String logType : logTypes) {
            if (!LOG_TYPES.contains(logType)) {
                throw new AwsException("InvalidParameterValue",
                        "Invalid log type: " + logType + ". Valid values are audit and slowquery.", 400);
            }
        }
    }

    public void applyTo(NeptuneCluster cluster) {
        if (availabilityZones != null && !availabilityZones.isEmpty()) {
            cluster.setAvailabilityZones(availabilityZones);
        }
        if (backupRetentionPeriod != null) {
            cluster.setBackupRetentionPeriod(backupRetentionPeriod);
        }
        if (preferredBackupWindow != null && !preferredBackupWindow.isBlank()) {
            cluster.setPreferredBackupWindow(preferredBackupWindow);
        }
        if (preferredMaintenanceWindow != null && !preferredMaintenanceWindow.isBlank()) {
            cluster.setPreferredMaintenanceWindow(BackupWindows.lowerCase(preferredMaintenanceWindow));
        }
        if (dbSubnetGroupName != null && !dbSubnetGroupName.isBlank()) {
            cluster.setDbSubnetGroupName(dbSubnetGroupName);
        }
        if (dbClusterParameterGroupName != null && !dbClusterParameterGroupName.isBlank()) {
            cluster.setDbClusterParameterGroupName(dbClusterParameterGroupName);
        }
        if (vpcSecurityGroupIds != null) {
            cluster.setVpcSecurityGroupIds(vpcSecurityGroupIds);
        }
        if (storageEncrypted != null) {
            cluster.setStorageEncrypted(storageEncrypted);
        }
        if (kmsKeyId != null && !kmsKeyId.isBlank()) {
            cluster.setKmsKeyId(kmsKeyId);
        }
        if (storageType != null && !storageType.isBlank()) {
            cluster.setStorageType(storageType);
        }
        if (deletionProtection != null) {
            cluster.setDeletionProtection(deletionProtection);
        }
        if (copyTagsToSnapshot != null) {
            cluster.setCopyTagsToSnapshot(copyTagsToSnapshot);
        }
        if (enableLogTypes != null || disableLogTypes != null) {
            Set<String> logTypes = new LinkedHashSet<>(cluster.getEnabledCloudwatchLogsExports());
            if (disableLogTypes != null) {
                logTypes.removeAll(disableLogTypes);
            }
            if (enableLogTypes != null) {
                logTypes.addAll(enableLogTypes);
            }
            cluster.setEnabledCloudwatchLogsExports(new ArrayList<>(logTypes));
        }
        if (replicationSourceIdentifier != null && !replicationSourceIdentifier.isBlank()) {
            cluster.setReplicationSourceIdentifier(replicationSourceIdentifier);
        }
        if (serverlessV2MinCapacity != null) {
            cluster.setServerlessV2MinCapacity(serverlessV2MinCapacity);
        }
        if (serverlessV2MaxCapacity != null) {
            cluster.setServerlessV2MaxCapacity(serverlessV2MaxCapacity);
        }
        if (networkType != null && !networkType.isBlank()) {
            cluster.setNetworkType(networkType);
        }
    }
}
