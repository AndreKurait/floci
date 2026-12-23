package io.floci.aws.services.ecs.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ContainerInstance {

    private static final String GENERATED_EC2_INSTANCE_ID_PREFIX = "i-floci-";

    private String containerInstanceArn;
    private String ec2InstanceId;
    private String status;
    private int pendingTasksCount;
    private String statusReason;
    private boolean agentConnected;
    private String agentUpdateStatus;
    private String capacityProviderName;
    private long version;
    private Instant registeredAt;
    /** The agent's own {@code versionInfo}: agentHash, agentVersion and dockerVersion. */
    private Map<String, Object> versionInfo;
    private List<Map<String, Object>> registeredResources;
    private List<Map<String, Object>> remainingResources;
    private List<Attribute> attributes = new ArrayList<>();
    private volatile Map<String, String> tags = new HashMap<>();
    /** The profile of the EC2 instance behind it, whose role its tasks get from IMDS; not part of the API's shape. */
    private String iamInstanceProfileArn;
    /**
     * Whether the EC2 instance registered itself, as its ECS agent does; not part of the API's shape. Only then do its
     * tasks use its network and its directories: a RegisterContainerInstance call can name any instance.
     */
    private boolean selfRegistered;

    public String getContainerInstanceArn() { return containerInstanceArn; }
    public void setContainerInstanceArn(String containerInstanceArn) { this.containerInstanceArn = containerInstanceArn; }

    /** An {@code ec2InstanceId} for one registered without an identity document, which is no EC2 instance. */
    public static String generatedEc2InstanceId() {
        return GENERATED_EC2_INSTANCE_ID_PREFIX + UUID.randomUUID().toString().substring(0, 8);
    }

    /** Whether {@code ec2InstanceId} is an EC2 instance's, not null and not {@link #generatedEc2InstanceId}'s. */
    public static boolean namesEc2Instance(String ec2InstanceId) {
        return ec2InstanceId != null && !ec2InstanceId.startsWith(GENERATED_EC2_INSTANCE_ID_PREFIX);
    }

    public String getEc2InstanceId() { return ec2InstanceId; }
    public void setEc2InstanceId(String ec2InstanceId) { this.ec2InstanceId = ec2InstanceId; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public int getPendingTasksCount() { return pendingTasksCount; }
    public void setPendingTasksCount(int pendingTasksCount) { this.pendingTasksCount = pendingTasksCount; }

    public String getStatusReason() { return statusReason; }
    public void setStatusReason(String statusReason) { this.statusReason = statusReason; }

    public boolean isAgentConnected() { return agentConnected; }
    public void setAgentConnected(boolean agentConnected) { this.agentConnected = agentConnected; }

    public String getAgentUpdateStatus() { return agentUpdateStatus; }
    public void setAgentUpdateStatus(String agentUpdateStatus) { this.agentUpdateStatus = agentUpdateStatus; }

    public String getCapacityProviderName() { return capacityProviderName; }
    public void setCapacityProviderName(String capacityProviderName) { this.capacityProviderName = capacityProviderName; }

    public long getVersion() { return version; }
    public void setVersion(long version) { this.version = version; }

    public Instant getRegisteredAt() { return registeredAt; }
    public void setRegisteredAt(Instant registeredAt) { this.registeredAt = registeredAt; }

    public Map<String, Object> getVersionInfo() { return versionInfo; }
    public void setVersionInfo(Map<String, Object> versionInfo) { this.versionInfo = versionInfo; }

    public List<Map<String, Object>> getRegisteredResources() { return registeredResources; }
    public void setRegisteredResources(List<Map<String, Object>> resources) { this.registeredResources = resources; }

    public List<Map<String, Object>> getRemainingResources() { return remainingResources; }
    public void setRemainingResources(List<Map<String, Object>> resources) { this.remainingResources = resources; }

    public List<Attribute> getAttributes() { return attributes; }
    public void setAttributes(List<Attribute> attributes) { this.attributes = attributes; }

    public String getIamInstanceProfileArn() { return iamInstanceProfileArn; }
    public void setIamInstanceProfileArn(String iamInstanceProfileArn) { this.iamInstanceProfileArn = iamInstanceProfileArn; }

    public boolean isSelfRegistered() { return selfRegistered; }
    public void setSelfRegistered(boolean selfRegistered) { this.selfRegistered = selfRegistered; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }
}
