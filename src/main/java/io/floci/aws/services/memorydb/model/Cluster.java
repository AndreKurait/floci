package io.floci.aws.services.memorydb.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Cluster {

    private String name;
    private String accountId;
    private String region;
    private String description;
    private ClusterStatus status;
    private String nodeType;
    private int numberOfShards;
    private String engine;
    private String engineVersion;
    private String aclName;
    /** Null for a cluster stored before it was recorded. */
    private String subnetGroupName;
    private boolean tlsEnabled;
    private Endpoint clusterEndpoint;
    private String arn;
    private Instant createdAt;
    private int proxyPort;
    private String volumeId;
    private Map<String, String> tags = new LinkedHashMap<>();
    // Settings the cluster is given and reports, null for those it was not given.
    private Integer numberOfReplicasPerShard;
    private Boolean autoMinorVersionUpgrade;
    private String parameterGroupName;
    private List<String> securityGroupIds;
    private String maintenanceWindow;
    private String snapshotWindow;
    private Integer snapshotRetentionLimit;
    private String snsTopicArn;
    private String snsTopicStatus;

    // Transient fields — not persisted, restored on container restart
    private transient String containerId;
    private transient String containerHost;
    private transient int containerPort;

    public Cluster() {}

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getAccountId() { return accountId; }
    public void setAccountId(String accountId) { this.accountId = accountId; }

    public String getRegion() { return region; }
    public void setRegion(String region) { this.region = region; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public ClusterStatus getStatus() { return status; }
    public void setStatus(ClusterStatus status) { this.status = status; }

    public String getNodeType() { return nodeType; }
    public void setNodeType(String nodeType) { this.nodeType = nodeType; }

    public int getNumberOfShards() { return numberOfShards; }
    public void setNumberOfShards(int numberOfShards) { this.numberOfShards = numberOfShards; }

    public String getEngine() { return engine; }
    public void setEngine(String engine) { this.engine = engine; }

    public String getEngineVersion() { return engineVersion; }
    public void setEngineVersion(String engineVersion) { this.engineVersion = engineVersion; }

    public String getAclName() { return aclName; }
    public void setAclName(String aclName) { this.aclName = aclName; }

    public String getSubnetGroupName() { return subnetGroupName; }
    public void setSubnetGroupName(String subnetGroupName) { this.subnetGroupName = subnetGroupName; }

    public boolean isTlsEnabled() { return tlsEnabled; }
    public void setTlsEnabled(boolean tlsEnabled) { this.tlsEnabled = tlsEnabled; }

    public Endpoint getClusterEndpoint() { return clusterEndpoint; }
    public void setClusterEndpoint(Endpoint clusterEndpoint) { this.clusterEndpoint = clusterEndpoint; }

    public String getArn() { return arn; }
    public void setArn(String arn) { this.arn = arn; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public int getProxyPort() { return proxyPort; }
    public void setProxyPort(int proxyPort) { this.proxyPort = proxyPort; }

    public String getVolumeId() { return volumeId; }
    public void setVolumeId(String volumeId) { this.volumeId = volumeId; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) {
        this.tags = tags != null ? tags : new LinkedHashMap<>();
    }

    public Integer getNumberOfReplicasPerShard() { return numberOfReplicasPerShard; }
    public void setNumberOfReplicasPerShard(Integer replicas) { this.numberOfReplicasPerShard = replicas; }

    public Boolean getAutoMinorVersionUpgrade() { return autoMinorVersionUpgrade; }
    public void setAutoMinorVersionUpgrade(Boolean upgrade) { this.autoMinorVersionUpgrade = upgrade; }

    public String getParameterGroupName() { return parameterGroupName; }
    public void setParameterGroupName(String parameterGroupName) { this.parameterGroupName = parameterGroupName; }

    public List<String> getSecurityGroupIds() { return securityGroupIds; }
    public void setSecurityGroupIds(List<String> securityGroupIds) { this.securityGroupIds = securityGroupIds; }

    public String getMaintenanceWindow() { return maintenanceWindow; }
    public void setMaintenanceWindow(String maintenanceWindow) { this.maintenanceWindow = maintenanceWindow; }

    public String getSnapshotWindow() { return snapshotWindow; }
    public void setSnapshotWindow(String snapshotWindow) { this.snapshotWindow = snapshotWindow; }

    public Integer getSnapshotRetentionLimit() { return snapshotRetentionLimit; }
    public void setSnapshotRetentionLimit(Integer days) { this.snapshotRetentionLimit = days; }

    public String getSnsTopicArn() { return snsTopicArn; }
    public void setSnsTopicArn(String snsTopicArn) { this.snsTopicArn = snsTopicArn; }

    public String getSnsTopicStatus() { return snsTopicStatus; }
    public void setSnsTopicStatus(String snsTopicStatus) { this.snsTopicStatus = snsTopicStatus; }

    public String getContainerId() { return containerId; }
    public void setContainerId(String containerId) { this.containerId = containerId; }

    public String getContainerHost() { return containerHost; }
    public void setContainerHost(String containerHost) { this.containerHost = containerHost; }

    public int getContainerPort() { return containerPort; }
    public void setContainerPort(int containerPort) { this.containerPort = containerPort; }
}
