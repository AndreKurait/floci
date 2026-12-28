package io.floci.aws.services.batch.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class BatchJob {
    private String jobId;
    private String jobArn;
    private String jobName;
    private String jobQueue;
    private String jobQueueName;
    private String jobDefinition;
    private String jobDefinitionName;
    private int jobDefinitionRevision;
    private String status;
    private String statusReason;
    private long createdAt;
    private Long startedAt;
    private Long stoppedAt;
    private Map<String, String> parameters = new HashMap<>();
    private BatchContainerOverrides containerOverrides;
    /** The container of the job definition, with the vcpus, memory and instance type the job overrides. */
    private BatchContainerProperties containerProperties;
    private List<String> resolvedCommand = new ArrayList<>();
    private List<BatchKeyValue> resolvedEnvironment = new ArrayList<>();
    private List<BatchResourceRequirement> resourceRequirements = new ArrayList<>();
    private BatchRetryStrategy retryStrategy;
    private BatchTimeout timeout;
    private List<BatchAttempt> attempts = new ArrayList<>();
    private BatchAttemptContainer container = new BatchAttemptContainer();
    private volatile Map<String, String> tags = new HashMap<>();
    private String region;
    private String accountId;
    private String containerImage;
    private String executionRoleArn;
    private String pullPlatform;
    private String instanceProfile;
    private String arrayJobId;
    private Integer arrayIndex;
    private Integer arraySize;
    private BatchNodeProperties nodeProperties;
    private List<BatchNodeExecution> nodeExecutions = new ArrayList<>();
    private Map<String, Object> consumableResourceProperties;
    private Map<String, Long> takenResources;
    private List<BatchJobDependency> dependsOn = new ArrayList<>();
    private boolean cancelled;
    private boolean terminated;
    private String shareIdentifier;
    private Integer schedulingPriority;
    private Boolean propagateTags;
    private List<String> platformCapabilities = new ArrayList<>();

    public String getShareIdentifier() {
        return shareIdentifier;
    }

    public void setShareIdentifier(String shareIdentifier) {
        this.shareIdentifier = shareIdentifier;
    }

    /** The request's {@code schedulingPriorityOverride}, or else the job definition's priority. */
    public Integer getSchedulingPriority() {
        return schedulingPriority;
    }

    public void setSchedulingPriority(Integer schedulingPriority) {
        this.schedulingPriority = schedulingPriority;
    }

    /** As the request, or else the job definition, has it. */
    public Boolean getPropagateTags() {
        return propagateTags;
    }

    public void setPropagateTags(Boolean propagateTags) {
        this.propagateTags = propagateTags;
    }

    /** Those of the job definition, empty when it names none. */
    public List<String> getPlatformCapabilities() {
        return platformCapabilities;
    }

    public void setPlatformCapabilities(List<String> platformCapabilities) {
        this.platformCapabilities = platformCapabilities != null ? platformCapabilities : new ArrayList<>();
    }

    /** The jobs this one waits for, as the request names them; an array's children have the array's list. */
    public List<BatchJobDependency> getDependsOn() {
        return dependsOn;
    }

    public void setDependsOn(List<BatchJobDependency> dependsOn) {
        this.dependsOn = dependsOn != null ? dependsOn : new ArrayList<>();
    }

    /** Whether a CancelJob request was accepted for the job, which may still wait for others then. */
    public boolean isCancelled() {
        return cancelled;
    }

    public void setCancelled(boolean cancelled) {
        this.cancelled = cancelled;
    }

    /** Whether a TerminateJob request was accepted for the job. */
    public boolean isTerminated() {
        return terminated;
    }

    public void setTerminated(boolean terminated) {
        this.terminated = terminated;
    }

    /** The consumable resources the job needs, as the request or else the job definition names them. */
    public Map<String, Object> getConsumableResourceProperties() {
        return consumableResourceProperties;
    }

    public void setConsumableResourceProperties(Map<String, Object> consumableResourceProperties) {
        this.consumableResourceProperties = consumableResourceProperties;
    }

    /** How much of each consumable resource, by its ARN, the job uses from its start to its end, or null. */
    public Map<String, Long> getTakenResources() {
        return takenResources;
    }

    public void setTakenResources(Map<String, Long> takenResources) {
        this.takenResources = takenResources;
    }

    /** The job definition's execution role as the job was submitted, the Fargate image-pull identity. */
    public String getExecutionRoleArn() {
        return executionRoleArn;
    }

    public void setExecutionRoleArn(String executionRoleArn) {
        this.executionRoleArn = executionRoleArn;
    }

    /** {@code FARGATE} or {@code EC2}: whose role pulls the job's images, fixed when the job was submitted. */
    public String getPullPlatform() {
        return pullPlatform;
    }

    public void setPullPlatform(String pullPlatform) {
        this.pullPlatform = pullPlatform;
    }

    /** The instance profile of the queue's compute environment, as submitted: the EC2 image-pull identity. */
    public String getInstanceProfile() {
        return instanceProfile;
    }

    public void setInstanceProfile(String instanceProfile) {
        this.instanceProfile = instanceProfile;
    }

    public String getJobId() {
        return jobId;
    }

    public void setJobId(String jobId) {
        this.jobId = jobId;
    }

    public String getJobArn() {
        return jobArn;
    }

    public void setJobArn(String jobArn) {
        this.jobArn = jobArn;
    }

    public String getJobName() {
        return jobName;
    }

    public void setJobName(String jobName) {
        this.jobName = jobName;
    }

    public String getJobQueue() {
        return jobQueue;
    }

    public void setJobQueue(String jobQueue) {
        this.jobQueue = jobQueue;
    }

    public String getJobQueueName() {
        return jobQueueName;
    }

    public void setJobQueueName(String jobQueueName) {
        this.jobQueueName = jobQueueName;
    }

    public String getJobDefinition() {
        return jobDefinition;
    }

    public void setJobDefinition(String jobDefinition) {
        this.jobDefinition = jobDefinition;
    }

    public String getJobDefinitionName() {
        return jobDefinitionName;
    }

    public void setJobDefinitionName(String jobDefinitionName) {
        this.jobDefinitionName = jobDefinitionName;
    }

    public int getJobDefinitionRevision() {
        return jobDefinitionRevision;
    }

    public void setJobDefinitionRevision(int jobDefinitionRevision) {
        this.jobDefinitionRevision = jobDefinitionRevision;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getStatusReason() {
        return statusReason;
    }

    public void setStatusReason(String statusReason) {
        this.statusReason = statusReason;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(long createdAt) {
        this.createdAt = createdAt;
    }

    public Long getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(Long startedAt) {
        this.startedAt = startedAt;
    }

    public Long getStoppedAt() {
        return stoppedAt;
    }

    public void setStoppedAt(Long stoppedAt) {
        this.stoppedAt = stoppedAt;
    }

    public Map<String, String> getParameters() {
        return parameters;
    }

    public void setParameters(Map<String, String> parameters) {
        this.parameters = parameters != null ? parameters : new HashMap<>();
    }

    public BatchContainerOverrides getContainerOverrides() {
        return containerOverrides;
    }

    public void setContainerOverrides(BatchContainerOverrides containerOverrides) {
        this.containerOverrides = containerOverrides;
    }

    public BatchContainerProperties getContainerProperties() {
        return containerProperties;
    }

    public void setContainerProperties(BatchContainerProperties containerProperties) {
        this.containerProperties = containerProperties;
    }

    public List<String> getResolvedCommand() {
        return resolvedCommand;
    }

    public void setResolvedCommand(List<String> resolvedCommand) {
        this.resolvedCommand = resolvedCommand != null ? resolvedCommand : new ArrayList<>();
    }

    public List<BatchKeyValue> getResolvedEnvironment() {
        return resolvedEnvironment;
    }

    public void setResolvedEnvironment(List<BatchKeyValue> resolvedEnvironment) {
        this.resolvedEnvironment = resolvedEnvironment != null ? resolvedEnvironment : new ArrayList<>();
    }

    public List<BatchResourceRequirement> getResourceRequirements() {
        return resourceRequirements;
    }

    public void setResourceRequirements(List<BatchResourceRequirement> resourceRequirements) {
        this.resourceRequirements = resourceRequirements != null ? resourceRequirements : new ArrayList<>();
    }

    public BatchRetryStrategy getRetryStrategy() {
        return retryStrategy;
    }

    public void setRetryStrategy(BatchRetryStrategy retryStrategy) {
        this.retryStrategy = retryStrategy;
    }

    public BatchTimeout getTimeout() {
        return timeout;
    }

    public void setTimeout(BatchTimeout timeout) {
        this.timeout = timeout;
    }

    public List<BatchAttempt> getAttempts() {
        return attempts;
    }

    public void setAttempts(List<BatchAttempt> attempts) {
        this.attempts = attempts != null ? attempts : new ArrayList<>();
    }

    public BatchAttemptContainer getContainer() {
        return container;
    }

    public void setContainer(BatchAttemptContainer container) {
        this.container = container;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags != null ? tags : new HashMap<>();
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    public String getAccountId() {
        return accountId;
    }

    public void setAccountId(String accountId) {
        this.accountId = accountId;
    }

    public String getContainerImage() {
        return containerImage;
    }

    public void setContainerImage(String containerImage) {
        this.containerImage = containerImage;
    }

    public String getArrayJobId() {
        return arrayJobId;
    }

    public void setArrayJobId(String arrayJobId) {
        this.arrayJobId = arrayJobId;
    }

    public Integer getArrayIndex() {
        return arrayIndex;
    }

    public void setArrayIndex(Integer arrayIndex) {
        this.arrayIndex = arrayIndex;
    }

    public Integer getArraySize() {
        return arraySize;
    }

    public void setArraySize(Integer arraySize) {
        this.arraySize = arraySize;
    }

    public BatchNodeProperties getNodeProperties() {
        return nodeProperties;
    }

    public void setNodeProperties(BatchNodeProperties nodeProperties) {
        this.nodeProperties = nodeProperties;
    }

    public List<BatchNodeExecution> getNodeExecutions() {
        return nodeExecutions;
    }

    public void setNodeExecutions(List<BatchNodeExecution> nodeExecutions) {
        this.nodeExecutions = nodeExecutions != null ? nodeExecutions : new ArrayList<>();
    }
}
