package io.floci.aws.services.rds.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
public class DbInstance {

    /** The fallback for existing records and requests that do not name a storage type. */
    public static final String DEFAULT_STORAGE_TYPE = "gp2";

    private String dbInstanceIdentifier;
    private DatabaseEngine engine;
    // the engine name the request gave (aurora-postgresql, postgres, ...): the enum collapses the
    // Aurora names onto the community engine that backs them, which is not what AWS reports
    private String engineIdentifier;
    private String engineVersion;
    private String masterUsername;
    private String masterPassword;
    private String dbName;
    private String dbInstanceClass;
    private int allocatedStorage;
    private String storageType;
    // Null until a request names them; Describe then reports the gp3 baseline for gp3 and omits them otherwise.
    private Integer iops;
    private Integer storageThroughput;
    private DbInstanceEngineState engineState = DbInstanceEngineState.NONE;
    /** The RDS certificate authority for the instance; null on one stored before it was recorded. */
    private String caCertificateIdentifier;
    /** The license model the request named; null means the engine's default. */
    private String licenseModel;
    private volatile DbInstanceStatus status;
    private DbEndpoint endpoint;
    private boolean iamDatabaseAuthenticationEnabled;
    private String parameterGroupName;
    private String optionGroupName;
    private String dbSubnetGroupName;
    private String dbClusterIdentifier;
    private String vpcId;
    private List<String> vpcSecurityGroupIds = new ArrayList<>();
    private String availabilityZone;
    private boolean multiAz;
    // AWS defaults this to true when CreateDBInstance omits it (minor engine upgrades are
    // applied automatically unless explicitly opted out).
    private boolean autoMinorVersionUpgrade = true;
    private boolean storageEncrypted;
    private String kmsKeyId;
    // AWS defaults to one day of automated backups when CreateDBInstance omits it; a record
    // persisted before the field existed reads the same way.
    private int backupRetentionPeriod = 1;
    private String preferredBackupWindow;
    private String preferredMaintenanceWindow;
    private boolean copyTagsToSnapshot;
    private int promotionTier = 1;
    private String networkType = "IPV4";
    private boolean deletionProtection;
    /** The final snapshot that a delete took before it failed: the next delete that names it keeps it. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String finalSnapshotTaken;
    private boolean publiclyAccessible;
    /** MonitoringInterval documents 0 as its default. */
    private int monitoringInterval;
    private String monitoringRoleArn;
    private String databaseInsightsMode;
    private boolean performanceInsightsEnabled;
    private transient volatile Object telemetryRevision = new Object();
    /** PerformanceInsightsRetentionPeriod documents 7 days as its default. */
    private int performanceInsightsRetentionPeriod = 7;
    /** Absent unless the request named a key: the one Performance Insights data is encrypted with. */
    private String performanceInsightsKmsKeyId;
    /** EngineLifecycleSupport documents open-source-rds-extended-support as its default. */
    private String engineLifecycleSupport = DbInstanceSettings.ENGINE_LIFECYCLE_SUPPORT_ENABLED;
    private List<String> enabledCloudwatchLogsExports = new ArrayList<>();
    /** Absent unless storage autoscaling is on, which is how AWS reports it. */
    private Integer maxAllocatedStorage;
    private Map<String, String> subnetAvailabilityZones = new LinkedHashMap<>();
    private String dbiResourceId;
    /** The identifier it had, while what names it by that has yet to follow a rename. */
    private String renamedFrom;
    private String dbInstanceArn;
    private String masterUserSecretArn;
    private String masterUserSecretStatus;
    private String masterUserSecretKmsKeyId;
    private volatile Map<String, String> tags = new LinkedHashMap<>();
    /** The tags of the automated backups it has while its retention is above 0, which are not its own. */
    private volatile Map<String, String> automatedBackupTags = new LinkedHashMap<>();
    private List<DbRoleAssociation> associatedRoles = new ArrayList<>();
    private Instant createdAt;
    private int proxyPort;
    private Integer requestedPort;
    // With endpoints-in-vpc: the relay that serves this record's endpoint at its own address in
    // vpcEndpointSubnetId, and that address once it has one. They move with the endpoint, as the
    // proxy port does, when a blue/green switchover swaps endpoints.
    private String vpcEndpointId;
    private String vpcEndpointSubnetId;
    private String vpcEndpointAddress;
    // Relays the endpoint moved off whose removal Docker has not confirmed yet: they still forward to the proxy
    // port, so the record keeps it until each is gone.
    private List<String> staleVpcEndpointIds = new ArrayList<>();
    // Read replication links, kept on both ends the way DescribeDBInstances reports them: a
    // replica names its source, a source lists its replicas, by identifier within a Region and
    // by ARN across Regions. Null and empty on a standalone. The status is the "read
    // replication" StatusInfos entry: replicating, or terminated once a cross-Region source is
    // gone.
    private String readReplicaSourceDbInstanceIdentifier;
    private List<String> readReplicaDbInstanceIdentifiers = new ArrayList<>();
    /** The Multi-AZ DB cluster this instance is a read replica of, instead of an instance. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String readReplicaSourceDbClusterIdentifier;
    /** The ARNs of this instance's automated backups replicated to other Regions. */
    private List<String> automatedBackupReplicationArns = new ArrayList<>();
    private String readReplicationStatus;

    private String dockerVolumeName;
    private String volumeId;
    private String containerStorageResourceId;
    // Legacy records default to protected: only a confirmed never-started backend may change versions.
    private boolean backendNeverStarted;
    /**
     * Whether the first start of its database failed, as where its server refuses the parameter group, and it had no
     * later one that worked or failed in another way than for the parameter group. Its volume may then have the
     * engine's own files, which tie it to the engine version, but nobody was ever connected to write to it.
     */
    private boolean backendRefusedFirstStart;
    /**
     * The volume that the instance's server still sets up, null once it accepts connections: until then nobody is let
     * into the instance. A start of Floci replaces the volume only if {@code rds-volume-setups.json} names it too. An
     * earlier version drops this member when it writes the record, and so keeps the volume of an instance it finished.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String volumeBeingSetUp;
    /** Whether that volume took the place of one whose set-up had failed: if it fails too, none takes its place. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean volumeSetUpAgain;
    private boolean backendCleanupRequired;
    // An accepted deletion while Docker is starting must keep its backup choice across a restart.
    private Boolean deleteAutomatedBackupsAfterStart;
    private boolean managedSecretCleanupRequired;

    private transient String containerId;
    private transient String containerHost;
    private transient int containerPort;

    public DbInstance() {}

    public DbInstance(String dbInstanceIdentifier, DatabaseEngine engine, String engineVersion,
                      String masterUsername, String masterPassword, String dbName,
                      String dbInstanceClass, int allocatedStorage, DbInstanceStatus status,
                      DbEndpoint endpoint, boolean iamDatabaseAuthenticationEnabled,
                      String parameterGroupName, String dbClusterIdentifier,
                      Instant createdAt, int proxyPort) {
        this.dbInstanceIdentifier = dbInstanceIdentifier;
        this.engine = engine;
        this.engineVersion = engineVersion;
        this.masterUsername = masterUsername;
        this.masterPassword = masterPassword;
        this.dbName = dbName;
        this.dbInstanceClass = dbInstanceClass;
        this.allocatedStorage = allocatedStorage;
        this.status = status;
        this.endpoint = endpoint;
        this.iamDatabaseAuthenticationEnabled = iamDatabaseAuthenticationEnabled;
        this.parameterGroupName = parameterGroupName;
        this.dbClusterIdentifier = dbClusterIdentifier;
        this.createdAt = createdAt;
        this.proxyPort = proxyPort;
    }

    public String getDbInstanceIdentifier() { return dbInstanceIdentifier; }
    public void setDbInstanceIdentifier(String dbInstanceIdentifier) { this.dbInstanceIdentifier = dbInstanceIdentifier; }

    public DatabaseEngine getEngine() { return engine; }
    public void setEngine(DatabaseEngine engine) { this.engine = engine; }

    public String getEngineVersion() { return engineVersion; }
    public void setEngineVersion(String engineVersion) { this.engineVersion = engineVersion; }

    public String getMasterUsername() { return masterUsername; }
    public void setMasterUsername(String masterUsername) { this.masterUsername = masterUsername; }

    public String getMasterPassword() { return masterPassword; }
    public void setMasterPassword(String masterPassword) { this.masterPassword = masterPassword; }

    public String getDbName() { return dbName; }
    public void setDbName(String dbName) { this.dbName = dbName; }

    public String getDbInstanceClass() { return dbInstanceClass; }
    public void setDbInstanceClass(String dbInstanceClass) { this.dbInstanceClass = dbInstanceClass; }

    public String getStorageType() { return storageType != null ? storageType : DEFAULT_STORAGE_TYPE; }
    public void setStorageType(String storageType) { this.storageType = storageType; }

    public Integer getIops() { return iops; }
    public void setIops(Integer iops) { this.iops = iops; }

    public Integer getStorageThroughput() { return storageThroughput; }
    public void setStorageThroughput(Integer storageThroughput) { this.storageThroughput = storageThroughput; }

    /** What it has of the members only some engines take, never null. */
    public DbInstanceEngineState getEngineState() { return engineState; }
    public void setEngineState(DbInstanceEngineState engineState) {
        this.engineState = engineState == null ? DbInstanceEngineState.NONE : engineState;
    }

    public String getLicenseModel() { return licenseModel; }
    public void setLicenseModel(String licenseModel) { this.licenseModel = licenseModel; }
    public String getCaCertificateIdentifier() { return caCertificateIdentifier; }
    public void setCaCertificateIdentifier(String caCertificateIdentifier) {
        this.caCertificateIdentifier = caCertificateIdentifier;
    }

    public int getAllocatedStorage() { return allocatedStorage; }
    public void setAllocatedStorage(int allocatedStorage) { this.allocatedStorage = allocatedStorage; }

    public DbInstanceStatus getStatus() { return status; }
    public void setStatus(DbInstanceStatus status) { this.status = status; }

    public DbEndpoint getEndpoint() { return endpoint; }
    public void setEndpoint(DbEndpoint endpoint) { this.endpoint = endpoint; }

    public boolean isIamDatabaseAuthenticationEnabled() { return iamDatabaseAuthenticationEnabled; }
    public void setIamDatabaseAuthenticationEnabled(boolean iamDatabaseAuthenticationEnabled) {
        this.iamDatabaseAuthenticationEnabled = iamDatabaseAuthenticationEnabled;
    }

    public String getParameterGroupName() { return parameterGroupName; }
    public void setParameterGroupName(String parameterGroupName) { this.parameterGroupName = parameterGroupName; }

    public String getOptionGroupName() { return optionGroupName; }
    public void setOptionGroupName(String optionGroupName) { this.optionGroupName = optionGroupName; }

    public String getDbSubnetGroupName() { return dbSubnetGroupName; }
    public void setDbSubnetGroupName(String dbSubnetGroupName) { this.dbSubnetGroupName = dbSubnetGroupName; }

    public String getEngineIdentifier() { return engineIdentifier; }
    public void setEngineIdentifier(String engineIdentifier) { this.engineIdentifier = engineIdentifier; }

    public String getDbClusterIdentifier() { return dbClusterIdentifier; }
    public void setDbClusterIdentifier(String dbClusterIdentifier) { this.dbClusterIdentifier = dbClusterIdentifier; }

    public String getVpcId() { return vpcId; }
    public void setVpcId(String vpcId) { this.vpcId = vpcId; }

    public List<String> getVpcSecurityGroupIds() { return vpcSecurityGroupIds; }
    public void setVpcSecurityGroupIds(List<String> vpcSecurityGroupIds) {
        this.vpcSecurityGroupIds = vpcSecurityGroupIds != null ? new ArrayList<>(vpcSecurityGroupIds) : new ArrayList<>();
    }

    public String getAvailabilityZone() { return availabilityZone; }
    public void setAvailabilityZone(String availabilityZone) { this.availabilityZone = availabilityZone; }

    public boolean isMultiAz() { return multiAz; }
    public void setMultiAz(boolean multiAz) { this.multiAz = multiAz; }

    public boolean isAutoMinorVersionUpgrade() { return autoMinorVersionUpgrade; }
    public void setAutoMinorVersionUpgrade(boolean autoMinorVersionUpgrade) {
        this.autoMinorVersionUpgrade = autoMinorVersionUpgrade;
    }

    public boolean isPubliclyAccessible() { return publiclyAccessible; }
    public void setPubliclyAccessible(boolean publiclyAccessible) { this.publiclyAccessible = publiclyAccessible; }

    public Map<String, String> getSubnetAvailabilityZones() { return subnetAvailabilityZones; }
    public void setSubnetAvailabilityZones(Map<String, String> subnetAvailabilityZones) {
        this.subnetAvailabilityZones = subnetAvailabilityZones != null
                ? new LinkedHashMap<>(subnetAvailabilityZones)
                : new LinkedHashMap<>();
    }

    public String getDbiResourceId() { return dbiResourceId; }
    public void setDbiResourceId(String dbiResourceId) { this.dbiResourceId = dbiResourceId; }

    public String getRenamedFrom() { return renamedFrom; }
    public void setRenamedFrom(String renamedFrom) { this.renamedFrom = renamedFrom; }

    public String getDbInstanceArn() { return dbInstanceArn; }
    public void setDbInstanceArn(String dbInstanceArn) { this.dbInstanceArn = dbInstanceArn; }

    public String getMasterUserSecretArn() { return masterUserSecretArn; }
    public void setMasterUserSecretArn(String masterUserSecretArn) { this.masterUserSecretArn = masterUserSecretArn; }

    public String getMasterUserSecretStatus() { return masterUserSecretStatus; }
    public void setMasterUserSecretStatus(String masterUserSecretStatus) { this.masterUserSecretStatus = masterUserSecretStatus; }

    public boolean isStorageEncrypted() { return storageEncrypted; }
    public void setStorageEncrypted(boolean storageEncrypted) { this.storageEncrypted = storageEncrypted; }

    public String getKmsKeyId() { return kmsKeyId; }
    public void setKmsKeyId(String kmsKeyId) { this.kmsKeyId = kmsKeyId; }

    public int getBackupRetentionPeriod() { return backupRetentionPeriod; }
    /** A retention of 0 ends the automated backups, and their tags with them. */
    public void setBackupRetentionPeriod(int backupRetentionPeriod) {
        this.backupRetentionPeriod = backupRetentionPeriod;
        if (backupRetentionPeriod == 0) {
            automatedBackupTags = new LinkedHashMap<>();
        }
    }

    public String getPreferredBackupWindow() { return preferredBackupWindow; }
    public void setPreferredBackupWindow(String preferredBackupWindow) { this.preferredBackupWindow = preferredBackupWindow; }

    public String getPreferredMaintenanceWindow() { return preferredMaintenanceWindow; }
    public void setPreferredMaintenanceWindow(String preferredMaintenanceWindow) { this.preferredMaintenanceWindow = preferredMaintenanceWindow; }

    public boolean isCopyTagsToSnapshot() { return copyTagsToSnapshot; }
    public void setCopyTagsToSnapshot(boolean copyTagsToSnapshot) { this.copyTagsToSnapshot = copyTagsToSnapshot; }

    public boolean isDeletionProtection() { return deletionProtection; }
    public void setDeletionProtection(boolean deletionProtection) { this.deletionProtection = deletionProtection; }

    public String getMasterUserSecretKmsKeyId() { return masterUserSecretKmsKeyId; }
    public void setMasterUserSecretKmsKeyId(String masterUserSecretKmsKeyId) { this.masterUserSecretKmsKeyId = masterUserSecretKmsKeyId; }

    public String getReadReplicaSourceDbInstanceIdentifier() { return readReplicaSourceDbInstanceIdentifier; }
    public void setReadReplicaSourceDbInstanceIdentifier(String readReplicaSourceDbInstanceIdentifier) {
        this.readReplicaSourceDbInstanceIdentifier = readReplicaSourceDbInstanceIdentifier;
    }

    public String getReadReplicaSourceDbClusterIdentifier() { return readReplicaSourceDbClusterIdentifier; }
    public void setReadReplicaSourceDbClusterIdentifier(String readReplicaSourceDbClusterIdentifier) {
        this.readReplicaSourceDbClusterIdentifier = readReplicaSourceDbClusterIdentifier;
    }

    public List<String> getAutomatedBackupReplicationArns() { return automatedBackupReplicationArns; }
    public void setAutomatedBackupReplicationArns(List<String> automatedBackupReplicationArns) {
        this.automatedBackupReplicationArns = automatedBackupReplicationArns != null
                ? new ArrayList<>(automatedBackupReplicationArns) : new ArrayList<>();
    }

    public List<String> getReadReplicaDbInstanceIdentifiers() { return readReplicaDbInstanceIdentifiers; }
    public void setReadReplicaDbInstanceIdentifiers(List<String> readReplicaDbInstanceIdentifiers) {
        this.readReplicaDbInstanceIdentifiers = readReplicaDbInstanceIdentifiers != null
                ? new ArrayList<>(readReplicaDbInstanceIdentifiers) : new ArrayList<>();
    }

    public String getReadReplicationStatus() { return readReplicationStatus; }
    public void setReadReplicationStatus(String readReplicationStatus) { this.readReplicationStatus = readReplicationStatus; }

    // Not a bean getter on purpose: the persisted form must carry only settable properties.
    public boolean hasReadReplicaSource() {
        return readReplicaSourceDbInstanceIdentifier != null && !readReplicaSourceDbInstanceIdentifier.isBlank()
                || readReplicaSourceDbClusterIdentifier != null;
    }

    public List<DbRoleAssociation> getAssociatedRoles() { return associatedRoles; }
    public void setAssociatedRoles(List<DbRoleAssociation> associatedRoles) {
        this.associatedRoles = associatedRoles != null ? new ArrayList<>(associatedRoles) : new ArrayList<>();
    }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags != null ? new LinkedHashMap<>(tags) : new LinkedHashMap<>(); }

    public Map<String, String> getAutomatedBackupTags() { return automatedBackupTags; }
    public void setAutomatedBackupTags(Map<String, String> tags) {
        this.automatedBackupTags = tags != null ? new LinkedHashMap<>(tags) : new LinkedHashMap<>();
    }

    /** Whether it has automated backups of its own; those of a cluster's instance are the cluster's. */
    public boolean keepsAutomatedBackups() {
        return backupRetentionPeriod > 0 && (dbClusterIdentifier == null || dbClusterIdentifier.isBlank());
    }

    /** Tags the automated backups that start with the retention it was just given. */
    public void tagStartedBackups(Map<String, String> tags) {
        setAutomatedBackupTags(keepsAutomatedBackups() ? tags : null);
    }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public int getProxyPort() { return proxyPort; }
    public void setProxyPort(int proxyPort) { this.proxyPort = proxyPort; }

    public Integer getRequestedPort() { return requestedPort; }
    public void setRequestedPort(Integer requestedPort) { this.requestedPort = requestedPort; }

    public String getVpcEndpointId() { return vpcEndpointId; }
    public void setVpcEndpointId(String vpcEndpointId) { this.vpcEndpointId = vpcEndpointId; }

    public String getVpcEndpointSubnetId() { return vpcEndpointSubnetId; }
    public void setVpcEndpointSubnetId(String vpcEndpointSubnetId) { this.vpcEndpointSubnetId = vpcEndpointSubnetId; }

    public String getVpcEndpointAddress() { return vpcEndpointAddress; }
    public void setVpcEndpointAddress(String vpcEndpointAddress) { this.vpcEndpointAddress = vpcEndpointAddress; }

    public List<String> getStaleVpcEndpointIds() { return staleVpcEndpointIds; }
    public void setStaleVpcEndpointIds(List<String> staleVpcEndpointIds) {
        this.staleVpcEndpointIds = staleVpcEndpointIds != null ? new ArrayList<>(staleVpcEndpointIds) : new ArrayList<>();
    }

    public String getDockerVolumeName() { return dockerVolumeName; }
    public void setDockerVolumeName(String dockerVolumeName) { this.dockerVolumeName = dockerVolumeName; }

    public String getVolumeId() { return volumeId; }
    public void setVolumeId(String volumeId) { this.volumeId = volumeId; }

    public String getContainerStorageResourceId() { return containerStorageResourceId; }
    public void setContainerStorageResourceId(String containerStorageResourceId) {
        this.containerStorageResourceId = containerStorageResourceId;
    }

    public boolean isBackendNeverStarted() { return backendNeverStarted; }
    public void setBackendNeverStarted(boolean backendNeverStarted) {
        this.backendNeverStarted = backendNeverStarted;
    }

    public boolean isBackendRefusedFirstStart() { return backendRefusedFirstStart; }
    public void setBackendRefusedFirstStart(boolean backendRefusedFirstStart) {
        this.backendRefusedFirstStart = backendRefusedFirstStart;
    }

    public Boolean getDeleteAutomatedBackupsAfterStart() { return deleteAutomatedBackupsAfterStart; }
    public void setDeleteAutomatedBackupsAfterStart(Boolean deleteAutomatedBackupsAfterStart) {
        this.deleteAutomatedBackupsAfterStart = deleteAutomatedBackupsAfterStart;
    }

    public String getVolumeBeingSetUp() { return volumeBeingSetUp; }
    public void setVolumeBeingSetUp(String volumeBeingSetUp) { this.volumeBeingSetUp = volumeBeingSetUp; }

    public Boolean getVolumeSetUpAgain() { return volumeSetUpAgain; }
    public void setVolumeSetUpAgain(Boolean volumeSetUpAgain) { this.volumeSetUpAgain = volumeSetUpAgain; }

    public boolean isBackendCleanupRequired() { return backendCleanupRequired; }
    public void setBackendCleanupRequired(boolean backendCleanupRequired) {
        this.backendCleanupRequired = backendCleanupRequired;
    }

    public boolean isManagedSecretCleanupRequired() { return managedSecretCleanupRequired; }
    public void setManagedSecretCleanupRequired(boolean managedSecretCleanupRequired) {
        this.managedSecretCleanupRequired = managedSecretCleanupRequired;
    }

    public String getContainerId() { return containerId; }
    public void setContainerId(String containerId) { this.containerId = containerId; }

    public String getContainerHost() { return containerHost; }
    public void setContainerHost(String containerHost) { this.containerHost = containerHost; }

    public int getContainerPort() { return containerPort; }
    public void setContainerPort(int containerPort) { this.containerPort = containerPort; }

    public int getMonitoringInterval() { return monitoringInterval; }
    public void setMonitoringInterval(int monitoringInterval) { this.monitoringInterval = monitoringInterval; }

    public String getMonitoringRoleArn() { return monitoringRoleArn; }
    public void setMonitoringRoleArn(String monitoringRoleArn) { this.monitoringRoleArn = monitoringRoleArn; }

    public String getDatabaseInsightsMode() { return databaseInsightsMode; }
    public void setDatabaseInsightsMode(String databaseInsightsMode) { this.databaseInsightsMode = databaseInsightsMode; }

    public boolean isPerformanceInsightsEnabled() { return performanceInsightsEnabled; }
    public void setPerformanceInsightsEnabled(boolean performanceInsightsEnabled) {
        if (this.performanceInsightsEnabled != performanceInsightsEnabled) {
            this.performanceInsightsEnabled = performanceInsightsEnabled;
            telemetryRevision = new Object();
        }
    }

    public Object telemetryRevision() { return telemetryRevision; }

    public int getPerformanceInsightsRetentionPeriod() { return performanceInsightsRetentionPeriod; }
    public void setPerformanceInsightsRetentionPeriod(int performanceInsightsRetentionPeriod) {
        this.performanceInsightsRetentionPeriod = performanceInsightsRetentionPeriod;
    }

    public String getPerformanceInsightsKmsKeyId() { return performanceInsightsKmsKeyId; }
    public void setPerformanceInsightsKmsKeyId(String performanceInsightsKmsKeyId) {
        this.performanceInsightsKmsKeyId = performanceInsightsKmsKeyId;
    }

    public String getEngineLifecycleSupport() { return engineLifecycleSupport; }
    public void setEngineLifecycleSupport(String engineLifecycleSupport) {
        this.engineLifecycleSupport = engineLifecycleSupport;
    }

    public List<String> getEnabledCloudwatchLogsExports() { return enabledCloudwatchLogsExports; }
    public void setEnabledCloudwatchLogsExports(List<String> enabledCloudwatchLogsExports) {
        this.enabledCloudwatchLogsExports = enabledCloudwatchLogsExports;
    }

    public Integer getMaxAllocatedStorage() { return maxAllocatedStorage; }
    public void setMaxAllocatedStorage(Integer maxAllocatedStorage) {
        this.maxAllocatedStorage = maxAllocatedStorage;
    }
    public int getPromotionTier() { return promotionTier; }
    public void setPromotionTier(int value) { promotionTier = value; }
    public String getNetworkType() { return networkType; }
    public void setNetworkType(String value) { networkType = value; }

    public String getFinalSnapshotTaken() { return finalSnapshotTaken; }
    public void setFinalSnapshotTaken(String finalSnapshotTaken) { this.finalSnapshotTaken = finalSnapshotTaken; }
}
