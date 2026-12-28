package io.floci.aws.services.batch.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class BatchContainerProperties {
    private String image;
    private List<String> command = new ArrayList<>();
    private List<BatchKeyValue> environment = new ArrayList<>();
    private List<BatchResourceRequirement> resourceRequirements = new ArrayList<>();
    private String jobRoleArn;
    private String executionRoleArn;
    private Map<String, Object> logConfiguration;
    private Map<String, Object> networkConfiguration;
    private Map<String, Object> ephemeralStorage;
    private Integer vcpus;
    private Integer memory;
    private String instanceType;
    private String user;
    private Boolean privileged;
    private Boolean readonlyRootFilesystem;
    private Boolean enableExecuteCommand;
    private List<Map<String, Object>> volumes = new ArrayList<>();
    private List<Map<String, Object>> mountPoints = new ArrayList<>();
    private List<Map<String, Object>> ulimits = new ArrayList<>();
    private List<Map<String, Object>> secrets = new ArrayList<>();
    private Map<String, Object> linuxParameters;
    private Map<String, Object> runtimePlatform;
    private Map<String, Object> fargatePlatformConfiguration;
    private Map<String, Object> repositoryCredentials;

    public String getImage() {
        return image;
    }

    public void setImage(String image) {
        this.image = image;
    }

    public List<String> getCommand() {
        return command;
    }

    public void setCommand(List<String> command) {
        this.command = command != null ? command : new ArrayList<>();
    }

    public List<BatchKeyValue> getEnvironment() {
        return environment;
    }

    public void setEnvironment(List<BatchKeyValue> environment) {
        this.environment = environment != null ? environment : new ArrayList<>();
    }

    public List<BatchResourceRequirement> getResourceRequirements() {
        return resourceRequirements;
    }

    public void setResourceRequirements(List<BatchResourceRequirement> resourceRequirements) {
        this.resourceRequirements = resourceRequirements != null ? resourceRequirements : new ArrayList<>();
    }

    public String getJobRoleArn() {
        return jobRoleArn;
    }

    public void setJobRoleArn(String jobRoleArn) {
        this.jobRoleArn = jobRoleArn;
    }

    public String getExecutionRoleArn() {
        return executionRoleArn;
    }

    public void setExecutionRoleArn(String executionRoleArn) {
        this.executionRoleArn = executionRoleArn;
    }

    public Map<String, Object> getLogConfiguration() {
        return logConfiguration;
    }

    public void setLogConfiguration(Map<String, Object> logConfiguration) {
        this.logConfiguration = logConfiguration;
    }

    public Map<String, Object> getNetworkConfiguration() {
        return networkConfiguration;
    }

    public void setNetworkConfiguration(Map<String, Object> networkConfiguration) {
        this.networkConfiguration = networkConfiguration;
    }

    public Map<String, Object> getEphemeralStorage() {
        return ephemeralStorage;
    }

    public void setEphemeralStorage(Map<String, Object> ephemeralStorage) {
        this.ephemeralStorage = ephemeralStorage;
    }

    public Integer getVcpus() {
        return vcpus;
    }

    public void setVcpus(Integer vcpus) {
        this.vcpus = vcpus;
    }

    public Integer getMemory() {
        return memory;
    }

    public void setMemory(Integer memory) {
        this.memory = memory;
    }

    public String getInstanceType() {
        return instanceType;
    }

    public void setInstanceType(String instanceType) {
        this.instanceType = instanceType;
    }

    public String getUser() {
        return user;
    }

    public void setUser(String user) {
        this.user = user;
    }

    public Boolean getPrivileged() {
        return privileged;
    }

    public void setPrivileged(Boolean privileged) {
        this.privileged = privileged;
    }

    public Boolean getReadonlyRootFilesystem() {
        return readonlyRootFilesystem;
    }

    public void setReadonlyRootFilesystem(Boolean readonlyRootFilesystem) {
        this.readonlyRootFilesystem = readonlyRootFilesystem;
    }

    public Boolean getEnableExecuteCommand() {
        return enableExecuteCommand;
    }

    public void setEnableExecuteCommand(Boolean enableExecuteCommand) {
        this.enableExecuteCommand = enableExecuteCommand;
    }

    public List<Map<String, Object>> getVolumes() {
        return volumes;
    }

    public void setVolumes(List<Map<String, Object>> volumes) {
        this.volumes = volumes != null ? volumes : new ArrayList<>();
    }

    public List<Map<String, Object>> getMountPoints() {
        return mountPoints;
    }

    public void setMountPoints(List<Map<String, Object>> mountPoints) {
        this.mountPoints = mountPoints != null ? mountPoints : new ArrayList<>();
    }

    public List<Map<String, Object>> getUlimits() {
        return ulimits;
    }

    public void setUlimits(List<Map<String, Object>> ulimits) {
        this.ulimits = ulimits != null ? ulimits : new ArrayList<>();
    }

    public List<Map<String, Object>> getSecrets() {
        return secrets;
    }

    public void setSecrets(List<Map<String, Object>> secrets) {
        this.secrets = secrets != null ? secrets : new ArrayList<>();
    }

    public Map<String, Object> getLinuxParameters() {
        return linuxParameters;
    }

    public void setLinuxParameters(Map<String, Object> linuxParameters) {
        this.linuxParameters = linuxParameters;
    }

    public Map<String, Object> getRuntimePlatform() {
        return runtimePlatform;
    }

    public void setRuntimePlatform(Map<String, Object> runtimePlatform) {
        this.runtimePlatform = runtimePlatform;
    }

    public Map<String, Object> getFargatePlatformConfiguration() {
        return fargatePlatformConfiguration;
    }

    public void setFargatePlatformConfiguration(Map<String, Object> fargatePlatformConfiguration) {
        this.fargatePlatformConfiguration = fargatePlatformConfiguration;
    }

    public Map<String, Object> getRepositoryCredentials() {
        return repositoryCredentials;
    }

    public void setRepositoryCredentials(Map<String, Object> repositoryCredentials) {
        this.repositoryCredentials = repositoryCredentials;
    }
}
