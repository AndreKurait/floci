package io.floci.aws.services.cloudformation.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class StackResource {
    private String logicalId;
    private String physicalId;
    private String resourceType;
    private String deletionPolicy;
    /** Whether {@link #deletionPolicy} is the default AWS gives the type, the template having set none. */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    private boolean deletionPolicyByDefault;
    private String status = "CREATE_IN_PROGRESS";
    private String statusReason;
    private String updateReplacePolicy;
    /** The template's {@code Metadata} of the resource with its functions resolved, as JSON; null when it has none. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String metadata;
    private Instant timestamp = Instant.now();
    private Map<String, String> attributes = new HashMap<>();
    /** The error code behind a failed status, for the caller that provisioned the resource. Not stored. */
    @JsonIgnore
    private String errorCode;

    public String getLogicalId() { return logicalId; }
    public void setLogicalId(String logicalId) { this.logicalId = logicalId; }
    public String getPhysicalId() { return physicalId; }
    public void setPhysicalId(String physicalId) { this.physicalId = physicalId; }
    public String getResourceType() { return resourceType; }
    public void setResourceType(String resourceType) { this.resourceType = resourceType; }
    public String getDeletionPolicy() { return deletionPolicy; }
    public void setDeletionPolicy(String deletionPolicy) { this.deletionPolicy = deletionPolicy; }
    public boolean isDeletionPolicyByDefault() { return deletionPolicyByDefault; }
    public void setDeletionPolicyByDefault(boolean deletionPolicyByDefault) {
        this.deletionPolicyByDefault = deletionPolicyByDefault;
    }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getStatusReason() { return statusReason; }
    public void setStatusReason(String statusReason) { this.statusReason = statusReason; }
    public String getErrorCode() { return errorCode; }
    public void setErrorCode(String errorCode) { this.errorCode = errorCode; }
    public String getUpdateReplacePolicy() { return updateReplacePolicy; }
    public void setUpdateReplacePolicy(String updateReplacePolicy) {
        this.updateReplacePolicy = updateReplacePolicy;
    }
    public String getMetadata() { return metadata; }
    public void setMetadata(String metadata) { this.metadata = metadata; }
    public Instant getTimestamp() { return timestamp; }
    public void setTimestamp(Instant timestamp) { this.timestamp = timestamp; }
    public Map<String, String> getAttributes() { return attributes; }
    public void setAttributes(Map<String, String> attributes) { this.attributes = attributes; }
}
