package io.floci.aws.services.docdb.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
public class DocDbCluster {
    private String masterUsername;
    private volatile Map<String, String> tags = new LinkedHashMap<>();

    private String dbClusterIdentifier;
    private String status;
    private String engineVersion;
    private String endpoint;
    private int port;
    private String readerEndpoint;
    private boolean iamDatabaseAuthenticationEnabled;
    private String dbClusterArn;
    private String dbClusterResourceId;
    /** The identifier it had, while what names it by that has yet to follow a rename. */
    private String renamedFrom;
    private List<String> dbClusterMembers = new ArrayList<>();
    private String dbSubnetGroupName;
    private String dbClusterParameterGroupName;
    private List<String> vpcSecurityGroupIds = new ArrayList<>();
    /** Fixed at create; a record persisted before the field reads empty and is filled with the default. */
    private List<String> availabilityZones = new ArrayList<>();
    private boolean storageEncrypted;
    private String kmsKeyId;
    // AWS defaults to one day of automated backups; a record persisted before the field reads the same
    private int backupRetentionPeriod = 1;
    private String preferredBackupWindow;
    private String preferredMaintenanceWindow;
    private boolean deletionProtection;
    /** The final snapshot that a delete took before it failed: the next delete that names it keeps it. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String finalSnapshotTaken;
    /** Whether a snapshot of the cluster takes the cluster's tags; a record persisted before the field reads false. */
    private boolean copyTagsToSnapshot;
    private String networkType = "IPV4";
    private String storageType = "standard";
    /** The capacity range of the cluster's serverless instances; null for a cluster without one. */
    private Double serverlessV2MinCapacity;
    private Double serverlessV2MaxCapacity;
    private Instant createdAt;

    // Docker / proxy runtime fields — persisted so cleanup works across restarts
    private String containerId;
    private String containerHost;
    private int containerPort;
    /** Names the cluster's data volume; null for a cluster whose data is not kept, in memory mode or mock mode. */
    private String volumeId;
    /**
     * Kept so a container started again after a restart takes the credentials its data was set up with, which a
     * snapshot authenticates with; never returned by the API.
     */
    private String masterPassword;

    public DocDbCluster (){}

    public String getMasterUsername(){return masterUsername;}
    public void setMasterUsername(String masterUsername){this.masterUsername = masterUsername;}

    public String getDbClusterIdentifier() { return dbClusterIdentifier; }
    public void setDbClusterIdentifier(String dbClusterIdentifier) { this.dbClusterIdentifier = dbClusterIdentifier; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getEngineVersion() { return engineVersion; }
    public void setEngineVersion(String engineVersion) { this.engineVersion = engineVersion; }

    public String getEndpoint() { return endpoint; }
    public void setEndpoint(String endpoint) { this.endpoint = endpoint; }

    public int getPort() { return port; }
    public void setPort(int port) { this.port = port; }

    public String getReaderEndpoint() { return readerEndpoint; }
    public void setReaderEndpoint(String readerEndpoint) { this.readerEndpoint = readerEndpoint; }

    public boolean isIamDatabaseAuthenticationEnabled() { return iamDatabaseAuthenticationEnabled; }
    public void setIamDatabaseAuthenticationEnabled(boolean iamDatabaseAuthenticationEnabled) {
        this.iamDatabaseAuthenticationEnabled = iamDatabaseAuthenticationEnabled;
    }

    public String getDbClusterArn() { return dbClusterArn; }
    public void setDbClusterArn(String dbClusterArn) { this.dbClusterArn = dbClusterArn; }

    public String getDbClusterResourceId() { return dbClusterResourceId; }
    public void setDbClusterResourceId(String dbClusterResourceId) { this.dbClusterResourceId = dbClusterResourceId; }

    public String getRenamedFrom() { return renamedFrom; }
    public void setRenamedFrom(String renamedFrom) { this.renamedFrom = renamedFrom; }

    public String getDbSubnetGroupName() { return dbSubnetGroupName; }
    public void setDbSubnetGroupName(String dbSubnetGroupName) { this.dbSubnetGroupName = dbSubnetGroupName; }
    public String getDbClusterParameterGroupName() { return dbClusterParameterGroupName; }
    public void setDbClusterParameterGroupName(String dbClusterParameterGroupName) { this.dbClusterParameterGroupName = dbClusterParameterGroupName; }
    public List<String> getVpcSecurityGroupIds() { return vpcSecurityGroupIds; }
    public void setVpcSecurityGroupIds(List<String> vpcSecurityGroupIds) { this.vpcSecurityGroupIds = vpcSecurityGroupIds == null ? new ArrayList<>() : vpcSecurityGroupIds; }
    public List<String> getAvailabilityZones() { return availabilityZones; }
    public void setAvailabilityZones(List<String> availabilityZones) {
        this.availabilityZones = availabilityZones != null ? new ArrayList<>(availabilityZones) : new ArrayList<>();
    }
    public boolean isStorageEncrypted() { return storageEncrypted; }
    public void setStorageEncrypted(boolean storageEncrypted) { this.storageEncrypted = storageEncrypted; }
    public String getKmsKeyId() { return kmsKeyId; }
    public void setKmsKeyId(String kmsKeyId) { this.kmsKeyId = kmsKeyId; }
    public int getBackupRetentionPeriod() { return backupRetentionPeriod; }
    public void setBackupRetentionPeriod(int backupRetentionPeriod) { this.backupRetentionPeriod = backupRetentionPeriod; }
    public String getPreferredBackupWindow() { return preferredBackupWindow; }
    public void setPreferredBackupWindow(String preferredBackupWindow) { this.preferredBackupWindow = preferredBackupWindow; }
    public String getPreferredMaintenanceWindow() { return preferredMaintenanceWindow; }
    public void setPreferredMaintenanceWindow(String preferredMaintenanceWindow) { this.preferredMaintenanceWindow = preferredMaintenanceWindow; }
    public boolean isDeletionProtection() { return deletionProtection; }
    public void setDeletionProtection(boolean deletionProtection) { this.deletionProtection = deletionProtection; }
    public boolean isCopyTagsToSnapshot() { return copyTagsToSnapshot; }
    public void setCopyTagsToSnapshot(boolean copyTagsToSnapshot) { this.copyTagsToSnapshot = copyTagsToSnapshot; }

    public String getNetworkType() { return networkType; }
    public void setNetworkType(String networkType) { this.networkType = networkType; }

    public String getStorageType() { return storageType; }
    public void setStorageType(String storageType) { this.storageType = storageType; }

    public Double getServerlessV2MinCapacity() { return serverlessV2MinCapacity; }
    public void setServerlessV2MinCapacity(Double serverlessV2MinCapacity) {
        this.serverlessV2MinCapacity = serverlessV2MinCapacity;
    }

    public Double getServerlessV2MaxCapacity() { return serverlessV2MaxCapacity; }
    public void setServerlessV2MaxCapacity(Double serverlessV2MaxCapacity) {
        this.serverlessV2MaxCapacity = serverlessV2MaxCapacity;
    }

    /** The serverless platform the cluster runs on, the default of a new one; null for a cluster without a range. */
    @JsonIgnore
    public String getServerlessV2PlatformVersion() {
        return serverlessV2MinCapacity == null && serverlessV2MaxCapacity == null ? null : "4";
    }

    public List<String> getDbClusterMembers() { return dbClusterMembers; }
    public void setDbClusterMembers(List<String> dbClusterMembers) {
        this.dbClusterMembers = dbClusterMembers != null ? new ArrayList<>(dbClusterMembers) : new ArrayList<>();
    }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public String getContainerId() { return containerId; }
    public void setContainerId(String containerId) { this.containerId = containerId; }

    public String getContainerHost() { return containerHost; }
    public void setContainerHost(String containerHost) { this.containerHost = containerHost; }

    public int getContainerPort() { return containerPort; }
    public void setContainerPort(int containerPort) { this.containerPort = containerPort; }

    public String getVolumeId() { return volumeId; }
    public void setVolumeId(String volumeId) { this.volumeId = volumeId; }

    public String getMasterPassword() { return masterPassword; }
    public void setMasterPassword(String masterPassword) { this.masterPassword = masterPassword; }

    public Map<String, String> getTags() { return tags; }

    /** Normalizes null: a record persisted before tags were stored deserializes without them. */
    public void setTags(Map<String, String> tags) {
        this.tags = tags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tags);
    }

    public String getFinalSnapshotTaken() { return finalSnapshotTaken; }
    public void setFinalSnapshotTaken(String finalSnapshotTaken) { this.finalSnapshotTaken = finalSnapshotTaken; }
}
