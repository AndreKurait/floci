package io.floci.aws.services.codebuild.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Build {
    public Build() {}

    private String id;
    private String arn;
    private Long buildNumber;
    // Volatile: the build's own thread writes these while callers read them.
    private volatile String buildStatus;
    private volatile Boolean buildComplete;
    private volatile String currentPhase;
    private String projectName;
    private String initiator;
    private Double startTime;
    private volatile Double endTime;
    private ProjectSource source;
    private ProjectArtifacts artifacts;
    private ProjectEnvironment environment;
    private volatile Map<String, Object> logs;
    private volatile List<BuildPhase> phases;
    private Integer timeoutInMinutes;
    private Integer queuedTimeoutInMinutes;
    private String encryptionKey;
    private Map<String, Object> vpcConfig;
    private String serviceRole;
    private String sourceVersion;
    private String resolvedSourceVersion;
    /** The variables the webhook event that started the build gives it. */
    @JsonIgnore
    private Map<String, String> webhookVariables = Map.of();

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getArn() { return arn; }
    public void setArn(String arn) { this.arn = arn; }

    public Long getBuildNumber() { return buildNumber; }
    public void setBuildNumber(Long buildNumber) { this.buildNumber = buildNumber; }

    public String getBuildStatus() { return buildStatus; }
    public void setBuildStatus(String buildStatus) { this.buildStatus = buildStatus; }

    public Boolean getBuildComplete() { return buildComplete; }
    public void setBuildComplete(Boolean buildComplete) { this.buildComplete = buildComplete; }

    public String getCurrentPhase() { return currentPhase; }
    public void setCurrentPhase(String currentPhase) { this.currentPhase = currentPhase; }

    public String getProjectName() { return projectName; }
    public void setProjectName(String projectName) { this.projectName = projectName; }

    public String getInitiator() { return initiator; }
    public void setInitiator(String initiator) { this.initiator = initiator; }

    public Double getStartTime() { return startTime; }
    public void setStartTime(Double startTime) { this.startTime = startTime; }

    public Double getEndTime() { return endTime; }
    public void setEndTime(Double endTime) { this.endTime = endTime; }

    public ProjectSource getSource() { return source; }
    public void setSource(ProjectSource source) { this.source = source; }

    public ProjectArtifacts getArtifacts() { return artifacts; }
    public void setArtifacts(ProjectArtifacts artifacts) { this.artifacts = artifacts; }

    public ProjectEnvironment getEnvironment() { return environment; }
    public void setEnvironment(ProjectEnvironment environment) { this.environment = environment; }

    public Map<String, Object> getLogs() { return logs; }
    public void setLogs(Map<String, Object> logs) { this.logs = logs; }

    public List<BuildPhase> getPhases() { return phases; }
    public void setPhases(List<BuildPhase> phases) { this.phases = phases; }

    public Integer getTimeoutInMinutes() { return timeoutInMinutes; }
    public void setTimeoutInMinutes(Integer timeoutInMinutes) { this.timeoutInMinutes = timeoutInMinutes; }

    public Integer getQueuedTimeoutInMinutes() { return queuedTimeoutInMinutes; }
    public void setQueuedTimeoutInMinutes(Integer queuedTimeoutInMinutes) { this.queuedTimeoutInMinutes = queuedTimeoutInMinutes; }

    public String getEncryptionKey() { return encryptionKey; }
    public void setEncryptionKey(String encryptionKey) { this.encryptionKey = encryptionKey; }

    /** The project's service role as the build was started, which a later UpdateProject does not change. */
    public String getServiceRole() { return serviceRole; }
    public void setServiceRole(String serviceRole) { this.serviceRole = serviceRole; }

    public Map<String, Object> getVpcConfig() { return vpcConfig; }
    public void setVpcConfig(Map<String, Object> vpcConfig) { this.vpcConfig = vpcConfig; }

    /**
     * Ends the build in one step for {@link #snapshot()}. It is marked complete last, so a thread that watches this
     * object for that finds the final status too. {@code completedPhase} may be null.
     */
    public synchronized void finish(String status, double endTime, BuildPhase completedPhase) {
        if (completedPhase != null) {
            if (phases == null) {
                phases = new CopyOnWriteArrayList<>();
            }
            phases.add(completedPhase);
        }
        setCurrentPhase("COMPLETED");
        setEndTime(endTime);
        setBuildStatus(status);
        setBuildComplete(true);
    }

    /** A copy of the build as it is now: still running, or ended with everything {@link #finish} sets. */
    public synchronized Build snapshot() {
        Build copy = new Build();
        copy.id = id;
        copy.arn = arn;
        copy.buildNumber = buildNumber;
        copy.buildStatus = buildStatus;
        copy.buildComplete = buildComplete;
        copy.currentPhase = currentPhase;
        copy.projectName = projectName;
        copy.initiator = initiator;
        copy.startTime = startTime;
        copy.endTime = endTime;
        copy.source = source;
        copy.artifacts = artifacts;
        copy.environment = environment;
        copy.logs = logs;
        copy.phases = phases != null ? new ArrayList<>(phases) : null;
        copy.timeoutInMinutes = timeoutInMinutes;
        copy.queuedTimeoutInMinutes = queuedTimeoutInMinutes;
        copy.encryptionKey = encryptionKey;
        copy.vpcConfig = vpcConfig;
        copy.serviceRole = serviceRole;
        copy.sourceVersion = sourceVersion;
        copy.resolvedSourceVersion = resolvedSourceVersion;
        copy.webhookVariables = webhookVariables;
        return copy;
    }
    public String getSourceVersion() { return sourceVersion; }
    public void setSourceVersion(String sourceVersion) { this.sourceVersion = sourceVersion; }

    public String getResolvedSourceVersion() { return resolvedSourceVersion; }
    public void setResolvedSourceVersion(String resolvedSourceVersion) { this.resolvedSourceVersion = resolvedSourceVersion; }

    public Map<String, String> getWebhookVariables() { return webhookVariables; }
    public void setWebhookVariables(Map<String, String> webhookVariables) { this.webhookVariables = webhookVariables; }
}
