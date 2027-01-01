package io.floci.aws.services.redshift.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
public class Cluster {
    private String clusterIdentifier;
    private String nodeType;
    private String masterUsername;
    private String masterPassword;
    private String masterPasswordSecretArn;
    private String masterPasswordSecretKmsKeyId;
    private String clusterStatus;
    private Endpoint endpoint;
    private String clusterSubnetGroupName;
    private String clusterParameterGroupName;
    private List<String> vpcSecurityGroupIds = new ArrayList<>();
    private List<String> iamRoleArns = new ArrayList<>();
    private String defaultIamRoleArn;

    public String getClusterIdentifier() { return clusterIdentifier; }
    public void setClusterIdentifier(String clusterIdentifier) { this.clusterIdentifier = clusterIdentifier; }
    public String getNodeType() { return nodeType; }
    public void setNodeType(String nodeType) { this.nodeType = nodeType; }
    public String getMasterUsername() { return masterUsername; }
    public void setMasterUsername(String masterUsername) { this.masterUsername = masterUsername; }
    public String getMasterPassword() { return masterPassword; }
    public void setMasterPassword(String masterPassword) { this.masterPassword = masterPassword; }
    public String getMasterPasswordSecretArn() { return masterPasswordSecretArn; }
    public void setMasterPasswordSecretArn(String masterPasswordSecretArn) { this.masterPasswordSecretArn = masterPasswordSecretArn; }
    public String getMasterPasswordSecretKmsKeyId() { return masterPasswordSecretKmsKeyId; }
    public void setMasterPasswordSecretKmsKeyId(String masterPasswordSecretKmsKeyId) { this.masterPasswordSecretKmsKeyId = masterPasswordSecretKmsKeyId; }
    public String getClusterStatus() { return clusterStatus; }
    public void setClusterStatus(String clusterStatus) { this.clusterStatus = clusterStatus; }
    public Endpoint getEndpoint() { return endpoint; }
    public void setEndpoint(Endpoint endpoint) { this.endpoint = endpoint; }
    public String getClusterSubnetGroupName() { return clusterSubnetGroupName; }
    public void setClusterSubnetGroupName(String clusterSubnetGroupName) { this.clusterSubnetGroupName = clusterSubnetGroupName; }
    public String getClusterParameterGroupName() { return clusterParameterGroupName; }
    public void setClusterParameterGroupName(String clusterParameterGroupName) { this.clusterParameterGroupName = clusterParameterGroupName; }
    public List<String> getVpcSecurityGroupIds() { return vpcSecurityGroupIds; }
    public void setVpcSecurityGroupIds(List<String> vpcSecurityGroupIds) { this.vpcSecurityGroupIds = vpcSecurityGroupIds; }
    public List<String> getIamRoleArns() { return iamRoleArns; }
    public void setIamRoleArns(List<String> iamRoleArns) { this.iamRoleArns = iamRoleArns; }
    public String getDefaultIamRoleArn() { return defaultIamRoleArn; }
    public void setDefaultIamRoleArn(String defaultIamRoleArn) { this.defaultIamRoleArn = defaultIamRoleArn; }

    // Audit logging configuration set by EnableLogging.
    private boolean loggingEnabled = false;
    private String loggingBucketName;
    private String loggingS3KeyPrefix;

    public boolean isLoggingEnabled() { return loggingEnabled; }
    public void setLoggingEnabled(boolean loggingEnabled) { this.loggingEnabled = loggingEnabled; }
    public String getLoggingBucketName() { return loggingBucketName; }
    public void setLoggingBucketName(String loggingBucketName) { this.loggingBucketName = loggingBucketName; }
    public String getLoggingS3KeyPrefix() { return loggingS3KeyPrefix; }
    public void setLoggingS3KeyPrefix(String loggingS3KeyPrefix) { this.loggingS3KeyPrefix = loggingS3KeyPrefix; }

    private String loggingDestinationType;
    private String loggingRegion;
    private List<String> loggingExports;
    private boolean userActivityLoggingEnabled;
    private String loggingS3TableKmsKeyId;
    private String loggingS3TableGranularity;

    public String getLoggingDestinationType() { return loggingDestinationType; }
    public void setLoggingDestinationType(String loggingDestinationType) { this.loggingDestinationType = loggingDestinationType; }
    public String getLoggingRegion() { return loggingRegion; }
    public void setLoggingRegion(String loggingRegion) { this.loggingRegion = loggingRegion; }
    public List<String> getLoggingExports() { return loggingExports; }
    public void setLoggingExports(List<String> loggingExports) { this.loggingExports = loggingExports; }
    public boolean isUserActivityLoggingEnabled() { return userActivityLoggingEnabled; }
    public void setUserActivityLoggingEnabled(boolean userActivityLoggingEnabled) {
        this.userActivityLoggingEnabled = userActivityLoggingEnabled;
    }
    public String getLoggingS3TableKmsKeyId() { return loggingS3TableKmsKeyId; }
    public void setLoggingS3TableKmsKeyId(String loggingS3TableKmsKeyId) { this.loggingS3TableKmsKeyId = loggingS3TableKmsKeyId; }
    public String getLoggingS3TableGranularity() { return loggingS3TableGranularity; }
    public void setLoggingS3TableGranularity(String loggingS3TableGranularity) { this.loggingS3TableGranularity = loggingS3TableGranularity; }

    private Instant lastSuccessfulDeliveryTime;
    private Instant lastFailureTime;
    private String lastFailureMessage;

    public Instant getLastSuccessfulDeliveryTime() { return lastSuccessfulDeliveryTime; }
    public void setLastSuccessfulDeliveryTime(Instant lastSuccessfulDeliveryTime) {
        this.lastSuccessfulDeliveryTime = lastSuccessfulDeliveryTime;
    }
    public Instant getLastFailureTime() { return lastFailureTime; }
    public void setLastFailureTime(Instant lastFailureTime) { this.lastFailureTime = lastFailureTime; }
    public String getLastFailureMessage() { return lastFailureMessage; }
    public void setLastFailureMessage(String lastFailureMessage) { this.lastFailureMessage = lastFailureMessage; }

    private long loggingGeneration;

    public long getLoggingGeneration() { return loggingGeneration; }
    public void setLoggingGeneration(long loggingGeneration) { this.loggingGeneration = loggingGeneration; }

    // Cross-region snapshot copy (EnableSnapshotCopy). Enabled exactly when the destination is set.
    private String snapshotCopyDestinationRegion;
    private Integer snapshotCopyRetentionPeriod;
    private Integer snapshotCopyManualRetentionPeriod;
    private String snapshotCopyGrantName;
    // Only snapshots taken after this instant are copied, as AWS copies from the moment copy is enabled.
    private Instant snapshotCopyEnabledAt;
    private String snapshotScheduleIdentifier;
    private Instant automatedSnapshotAnchor;
    private String snapshotRegion;
    private Integer automatedSnapshotRetentionPeriod;
    private String snapshotGeneration;

    public String getSnapshotGeneration() { return snapshotGeneration; }
    public void setSnapshotGeneration(String value) { snapshotGeneration = value; }

    public Instant getAutomatedSnapshotAnchor() { return automatedSnapshotAnchor; }
    public void setAutomatedSnapshotAnchor(Instant value) { automatedSnapshotAnchor = value; }
    public String getSnapshotRegion() { return snapshotRegion; }
    public void setSnapshotRegion(String value) { snapshotRegion = value; }
    public int getAutomatedSnapshotRetentionPeriod() {
        return automatedSnapshotRetentionPeriod == null ? 1 : automatedSnapshotRetentionPeriod;
    }
    public void setAutomatedSnapshotRetentionPeriod(Integer value) { automatedSnapshotRetentionPeriod = value; }

    public String getSnapshotCopyDestinationRegion() { return snapshotCopyDestinationRegion; }
    public void setSnapshotCopyDestinationRegion(String snapshotCopyDestinationRegion) { this.snapshotCopyDestinationRegion = snapshotCopyDestinationRegion; }
    public Integer getSnapshotCopyRetentionPeriod() { return snapshotCopyRetentionPeriod; }
    public void setSnapshotCopyRetentionPeriod(Integer snapshotCopyRetentionPeriod) { this.snapshotCopyRetentionPeriod = snapshotCopyRetentionPeriod; }
    public Integer getSnapshotCopyManualRetentionPeriod() { return snapshotCopyManualRetentionPeriod; }
    public void setSnapshotCopyManualRetentionPeriod(Integer snapshotCopyManualRetentionPeriod) { this.snapshotCopyManualRetentionPeriod = snapshotCopyManualRetentionPeriod; }
    public Instant getSnapshotCopyEnabledAt() { return snapshotCopyEnabledAt; }
    public void setSnapshotCopyEnabledAt(Instant snapshotCopyEnabledAt) { this.snapshotCopyEnabledAt = snapshotCopyEnabledAt; }
    public String getSnapshotCopyGrantName() { return snapshotCopyGrantName; }
    public void setSnapshotCopyGrantName(String snapshotCopyGrantName) { this.snapshotCopyGrantName = snapshotCopyGrantName; }
    public String getSnapshotScheduleIdentifier() { return snapshotScheduleIdentifier; }
    public void setSnapshotScheduleIdentifier(String snapshotScheduleIdentifier) { this.snapshotScheduleIdentifier = snapshotScheduleIdentifier; }

    private boolean multiAZ = false;

    public boolean isMultiAZ() { return multiAZ; }
    public void setMultiAZ(boolean multiAZ) { this.multiAZ = multiAZ; }

    // Settings the emulated engine does not act on. They are stored as given and returned by Describe;
    // null means the request never gave one.
    private Boolean encrypted;
    private String kmsKeyId;
    private String preferredMaintenanceWindow;
    private Boolean allowVersionUpgrade;
    private Boolean enhancedVpcRouting;
    private String availabilityZone;
    private Boolean availabilityZoneRelocation;
    private String maintenanceTrackName;
    private Integer numberOfNodes;
    private String clusterVersion;

    /** The cluster's latest resize; null for a cluster that was never resized. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private ResizeStatus lastResize;

    public static final String DEFAULT_MAINTENANCE_TRACK = "current";
    public static final String DEFAULT_CLUSTER_VERSION = "1.0";

    public Boolean getEncrypted() { return encrypted; }
    public void setEncrypted(Boolean encrypted) { this.encrypted = encrypted; }
    public String getKmsKeyId() { return kmsKeyId; }
    public void setKmsKeyId(String kmsKeyId) { this.kmsKeyId = kmsKeyId; }
    public String getPreferredMaintenanceWindow() { return preferredMaintenanceWindow; }
    public void setPreferredMaintenanceWindow(String preferredMaintenanceWindow) {
        this.preferredMaintenanceWindow = preferredMaintenanceWindow;
    }
    public Boolean getAllowVersionUpgrade() { return allowVersionUpgrade; }
    public void setAllowVersionUpgrade(Boolean allowVersionUpgrade) { this.allowVersionUpgrade = allowVersionUpgrade; }
    public Boolean getEnhancedVpcRouting() { return enhancedVpcRouting; }
    public void setEnhancedVpcRouting(Boolean enhancedVpcRouting) { this.enhancedVpcRouting = enhancedVpcRouting; }
    public String getAvailabilityZone() { return availabilityZone; }
    public void setAvailabilityZone(String availabilityZone) { this.availabilityZone = availabilityZone; }
    public Boolean getAvailabilityZoneRelocation() { return availabilityZoneRelocation; }
    public void setAvailabilityZoneRelocation(Boolean availabilityZoneRelocation) {
        this.availabilityZoneRelocation = availabilityZoneRelocation;
    }
    /** A cluster no request put on a track is on the current track, as AWS assigns it. */
    public String getMaintenanceTrackName() {
        return maintenanceTrackName == null ? DEFAULT_MAINTENANCE_TRACK : maintenanceTrackName;
    }
    public void setMaintenanceTrackName(String maintenanceTrackName) { this.maintenanceTrackName = maintenanceTrackName; }
    /** A cluster no request gave a node count has one node, as a single-node cluster on AWS does. */
    public int getNumberOfNodes() {
        return numberOfNodes == null ? 1 : numberOfNodes;
    }
    public void setNumberOfNodes(Integer numberOfNodes) { this.numberOfNodes = numberOfNodes; }
    public ResizeStatus getLastResize() { return lastResize; }
    public void setLastResize(ResizeStatus lastResize) { this.lastResize = lastResize; }
    /** A cluster no request gave a version runs version 1.0, the one version Redshift offers. */
    public String getClusterVersion() {
        return clusterVersion == null ? DEFAULT_CLUSTER_VERSION : clusterVersion;
    }
    public void setClusterVersion(String clusterVersion) { this.clusterVersion = clusterVersion; }

    /** Private unless a request made it public, as on AWS. A cluster stored without the setting is private too. */
    private boolean publiclyAccessible = false;

    public boolean isPubliclyAccessible() { return publiclyAccessible; }
    public void setPubliclyAccessible(boolean publiclyAccessible) { this.publiclyAccessible = publiclyAccessible; }

    // Real backend address of this cluster's PostgreSQL container. `endpoint` now points at the
    // auth proxy, not the container, so the container address is kept here for proxy wiring and
    // for restarting the proxy after a reboot or an adopt-on-startup.
    private String containerHost = null;
    private int containerPort = 0;

    // Host port the cluster's auth proxy binds. Kept stable across reboot and adopt so the
    // advertised endpoint does not change.
    private int proxyPort = 0;

    public String getContainerHost() { return containerHost; }
    public void setContainerHost(String containerHost) { this.containerHost = containerHost; }
    public int getContainerPort() { return containerPort; }
    public void setContainerPort(int containerPort) { this.containerPort = containerPort; }
    public int getProxyPort() { return proxyPort; }
    public void setProxyPort(int proxyPort) { this.proxyPort = proxyPort; }

    private volatile Map<String, String> tags = new LinkedHashMap<>();

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }

    /** The resource policy {@code PutResourcePolicy} set, kept with the cluster so it goes with it. */
    private String resourcePolicy;
    // The unique id the policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them when
    // the policy is saved. Left out of a stored record when empty.
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> resourcePolicyPrincipalIds;

    public String getResourcePolicy() { return resourcePolicy; }
    public void setResourcePolicy(String resourcePolicy) { this.resourcePolicy = resourcePolicy; }

    public Map<String, String> getResourcePolicyPrincipalIds() { return resourcePolicyPrincipalIds; }
    public void setResourcePolicyPrincipalIds(Map<String, String> resourcePolicyPrincipalIds) {
        this.resourcePolicyPrincipalIds = resourcePolicyPrincipalIds;
    }
}
