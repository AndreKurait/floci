package io.floci.aws.services.codedeploy.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Deployment {
    public Deployment() {}

    private String deploymentId;
    private String applicationName;
    private String deploymentGroupName;
    private String deploymentConfigName;
    // State transitions publish preceding deployment metadata to readers on other threads.
    private volatile String status;
    private Map<String, Object> revision;
    private Double createTime;
    private volatile Double startTime;
    private volatile Double completeTime;
    private volatile Map<String, String> errorInformation;
    private String description;
    private String creator;
    private String computePlatform;
    private String fileExistsBehavior;
    private Map<String, Object> autoRollbackConfiguration;
    private volatile Map<String, String> rollbackInfo;

    public String getDeploymentId() { return deploymentId; }
    public void setDeploymentId(String deploymentId) { this.deploymentId = deploymentId; }

    public String getApplicationName() { return applicationName; }
    public void setApplicationName(String applicationName) { this.applicationName = applicationName; }

    public String getDeploymentGroupName() { return deploymentGroupName; }
    public void setDeploymentGroupName(String deploymentGroupName) { this.deploymentGroupName = deploymentGroupName; }

    public String getDeploymentConfigName() { return deploymentConfigName; }
    public void setDeploymentConfigName(String deploymentConfigName) { this.deploymentConfigName = deploymentConfigName; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public Map<String, Object> getRevision() { return revision; }
    public void setRevision(Map<String, Object> revision) { this.revision = revision; }

    public Double getCreateTime() { return createTime; }
    public void setCreateTime(Double createTime) { this.createTime = createTime; }

    public Double getStartTime() { return startTime; }
    public void setStartTime(Double startTime) { this.startTime = startTime; }

    public Double getCompleteTime() { return completeTime; }
    public void setCompleteTime(Double completeTime) { this.completeTime = completeTime; }

    public Map<String, String> getErrorInformation() { return errorInformation; }
    public void setErrorInformation(Map<String, String> errorInformation) { this.errorInformation = errorInformation; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getCreator() { return creator; }
    public void setCreator(String creator) { this.creator = creator; }

    public String getComputePlatform() { return computePlatform; }
    public void setComputePlatform(String computePlatform) { this.computePlatform = computePlatform; }

    public String getFileExistsBehavior() { return fileExistsBehavior; }
    public void setFileExistsBehavior(String fileExistsBehavior) { this.fileExistsBehavior = fileExistsBehavior; }

    public Map<String, Object> getAutoRollbackConfiguration() { return autoRollbackConfiguration; }
    public void setAutoRollbackConfiguration(Map<String, Object> configuration) { this.autoRollbackConfiguration = configuration; }

    public Map<String, String> getRollbackInfo() { return rollbackInfo; }
    public void setRollbackInfo(Map<String, String> rollbackInfo) { this.rollbackInfo = rollbackInfo; }
}
