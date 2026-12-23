package io.floci.aws.services.batch.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.HashMap;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class BatchComputeEnvironment {
    private String computeEnvironmentName;
    private String computeEnvironmentArn;
    private String type;
    private String state;
    private String status;
    private String statusReason;
    private Map<String, Object> computeResources = new HashMap<>();
    private String serviceRole;
    private String context;
    private Integer unmanagedvCpus;
    private Map<String, Object> ecsSettings;
    private Map<String, Object> eksConfiguration;
    private Map<String, Object> updatePolicy;
    private volatile Map<String, String> tags = new HashMap<>();
    private long createdAt;
    private String region;
    private String accountId;

    public String getComputeEnvironmentName() {
        return computeEnvironmentName;
    }

    public void setComputeEnvironmentName(String computeEnvironmentName) {
        this.computeEnvironmentName = computeEnvironmentName;
    }

    public String getComputeEnvironmentArn() {
        return computeEnvironmentArn;
    }

    public void setComputeEnvironmentArn(String computeEnvironmentArn) {
        this.computeEnvironmentArn = computeEnvironmentArn;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getState() {
        return state;
    }

    public void setState(String state) {
        this.state = state;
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

    public Map<String, Object> getComputeResources() {
        return computeResources;
    }

    public void setComputeResources(Map<String, Object> computeResources) {
        this.computeResources = computeResources != null ? computeResources : new HashMap<>();
    }

    public String getServiceRole() {
        return serviceRole;
    }

    public void setServiceRole(String serviceRole) {
        this.serviceRole = serviceRole;
    }

    public String getContext() {
        return context;
    }

    public void setContext(String context) {
        this.context = context;
    }

    public Integer getUnmanagedvCpus() {
        return unmanagedvCpus;
    }

    public void setUnmanagedvCpus(Integer unmanagedvCpus) {
        this.unmanagedvCpus = unmanagedvCpus;
    }

    public Map<String, Object> getEcsSettings() {
        return ecsSettings;
    }

    public void setEcsSettings(Map<String, Object> ecsSettings) {
        this.ecsSettings = ecsSettings;
    }

    public Map<String, Object> getEksConfiguration() {
        return eksConfiguration;
    }

    public void setEksConfiguration(Map<String, Object> eksConfiguration) {
        this.eksConfiguration = eksConfiguration;
    }

    public Map<String, Object> getUpdatePolicy() {
        return updatePolicy;
    }

    public void setUpdatePolicy(Map<String, Object> updatePolicy) {
        this.updatePolicy = updatePolicy;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags != null ? tags : new HashMap<>();
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(long createdAt) {
        this.createdAt = createdAt;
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
}
