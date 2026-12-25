package io.floci.aws.services.docdb.model;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.BackupWindows;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Set;

/**
 * The placement, encryption, backup and snapshot settings of a DocumentDB cluster as a request carries
 * them: a null member is one the request left out — the AWS default on create, unchanged on modify.
 */
@RegisterForReflection
public record DocDbClusterSettings(String dbSubnetGroupName,
                                   String dbClusterParameterGroupName,
                                   List<String> vpcSecurityGroupIds,
                                   Boolean storageEncrypted,
                                   String kmsKeyId,
                                   Integer backupRetentionPeriod,
                                   String preferredBackupWindow,
                                   String preferredMaintenanceWindow,
                                   Boolean deletionProtection,
                                   List<String> availabilityZones,
                                   Boolean copyTagsToSnapshot,
                                   String networkType,
                                   String storageType,
                                   Double serverlessV2MinCapacity,
                                   Double serverlessV2MaxCapacity) {

    private static final Set<String> NETWORK_TYPES = Set.of("IPV4", "DUAL");
    private static final Set<String> STORAGE_TYPES = Set.of("standard", "iopt1");

    /** Settings that leave the network and storage type and the serverless capacities as they are. */
    public DocDbClusterSettings(String dbSubnetGroupName, String dbClusterParameterGroupName,
                                List<String> vpcSecurityGroupIds, Boolean storageEncrypted, String kmsKeyId,
                                Integer backupRetentionPeriod, String preferredBackupWindow,
                                String preferredMaintenanceWindow, Boolean deletionProtection,
                                List<String> availabilityZones, Boolean copyTagsToSnapshot) {
        this(dbSubnetGroupName, dbClusterParameterGroupName, vpcSecurityGroupIds, storageEncrypted, kmsKeyId,
                backupRetentionPeriod, preferredBackupWindow, preferredMaintenanceWindow, deletionProtection,
                availabilityZones, copyTagsToSnapshot, null, null, null, null);
    }

    /** Settings that leave the snapshot tag copying as it is too. */
    public DocDbClusterSettings(String dbSubnetGroupName, String dbClusterParameterGroupName,
                                List<String> vpcSecurityGroupIds, Boolean storageEncrypted, String kmsKeyId,
                                Integer backupRetentionPeriod, String preferredBackupWindow,
                                String preferredMaintenanceWindow, Boolean deletionProtection,
                                List<String> availabilityZones) {
        this(dbSubnetGroupName, dbClusterParameterGroupName, vpcSecurityGroupIds, storageEncrypted, kmsKeyId,
                backupRetentionPeriod, preferredBackupWindow, preferredMaintenanceWindow, deletionProtection,
                availabilityZones, null);
    }

    public static DocDbClusterSettings defaults() {
        return new DocDbClusterSettings(null, null, null, null, null, null, null, null, null, null, null);
    }

    public static DocDbClusterSettings unchanged() {
        return defaults();
    }

    /** The per-parameter checks a live account applies, with its wording. */
    public void validate() {
        if (kmsKeyId != null && !kmsKeyId.isBlank() && !Boolean.TRUE.equals(storageEncrypted)) {
            throw new AwsException("InvalidParameterCombination",
                    "You cannot specify KMS key for unencrypted clusters.", 400);
        }
        if (backupRetentionPeriod != null && (backupRetentionPeriod < 1 || backupRetentionPeriod > 354)) {
            throw new AwsException("InvalidParameterValue", "Invalid backup retention period: "
                    + backupRetentionPeriod + ". Retention period must be between 1 and 354.", 400);
        }
        if (preferredBackupWindow != null) {
            BackupWindows.parseBackupWindow(preferredBackupWindow);
        }
        if (preferredMaintenanceWindow != null) {
            BackupWindows.parseMaintenanceWindow(preferredMaintenanceWindow);
        }
        requireOneOf("network", networkType, NETWORK_TYPES, "DUAL, IPV4");
        requireOneOf("storage", storageType, STORAGE_TYPES, "iopt1, standard");
    }

    private static void requireOneOf(String what, String type, Set<String> known, String names) {
        if (type != null && !type.isBlank() && !known.contains(type)) {
            throw new AwsException("InvalidParameterValue",
                    "Invalid " + what + " type: " + type + ". Valid values are " + names + ".", 400);
        }
    }

    /** The same settings for a cluster with this encryption and key. */
    public DocDbClusterSettings encrypted(boolean encrypted, String keyId) {
        return new DocDbClusterSettings(dbSubnetGroupName, dbClusterParameterGroupName, vpcSecurityGroupIds,
                encrypted, keyId, backupRetentionPeriod, preferredBackupWindow, preferredMaintenanceWindow,
                deletionProtection, availabilityZones, copyTagsToSnapshot, networkType, storageType,
                serverlessV2MinCapacity, serverlessV2MaxCapacity);
    }

    public void applyTo(DocDbCluster cluster) {
        if (dbSubnetGroupName != null && !dbSubnetGroupName.isBlank()) {
            cluster.setDbSubnetGroupName(dbSubnetGroupName);
        }
        if (dbClusterParameterGroupName != null && !dbClusterParameterGroupName.isBlank()) {
            cluster.setDbClusterParameterGroupName(dbClusterParameterGroupName);
        }
        if (vpcSecurityGroupIds != null && !vpcSecurityGroupIds.isEmpty()) {
            cluster.setVpcSecurityGroupIds(List.copyOf(vpcSecurityGroupIds));
        }
        if (storageEncrypted != null) {
            cluster.setStorageEncrypted(storageEncrypted);
        }
        if (kmsKeyId != null && !kmsKeyId.isBlank()) {
            cluster.setKmsKeyId(kmsKeyId);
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
        if (deletionProtection != null) {
            cluster.setDeletionProtection(deletionProtection);
        }
        if (availabilityZones != null && !availabilityZones.isEmpty()) {
            cluster.setAvailabilityZones(availabilityZones);
        }
        if (copyTagsToSnapshot != null) {
            cluster.setCopyTagsToSnapshot(copyTagsToSnapshot);
        }
        if (networkType != null && !networkType.isBlank()) {
            cluster.setNetworkType(networkType);
        }
        if (storageType != null && !storageType.isBlank()) {
            cluster.setStorageType(storageType);
        }
        if (serverlessV2MinCapacity != null) {
            cluster.setServerlessV2MinCapacity(serverlessV2MinCapacity);
        }
        if (serverlessV2MaxCapacity != null) {
            cluster.setServerlessV2MaxCapacity(serverlessV2MaxCapacity);
        }
    }
}
