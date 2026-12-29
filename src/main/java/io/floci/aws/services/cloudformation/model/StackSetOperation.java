package io.floci.aws.services.cloudformation.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class StackSetOperation {
    private String operationId;
    private String stackSetName;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String stackSetId;
    /** CREATE, UPDATE or DELETE. */
    private String action;
    private String status = "SUCCEEDED";
    private Instant creationTimestamp = Instant.now();
    private Instant endTimestamp;
    /** What the request or the stack set resource asked for; null when it set no preferences. */
    private StackSetOperationPreferences operationPreferences;
    /** The digest of the request that started it, by which one sent again is known; null when no request did. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String requestDigest;
    /** Whether a DELETE leaves the stacks of its instances; null for the other actions. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean retainStacks;
    /** How it went in each account and Region; null for one stored without them. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private List<StackSetOperationResult> results;

    public StackSetOperation() {}

    public StackSetOperation(String operationId, String stackSetName, String action) {
        this.operationId = operationId;
        this.stackSetName = stackSetName;
        this.action = action;
    }

    public String getOperationId() { return operationId; }
    public void setOperationId(String operationId) { this.operationId = operationId; }
    public String getStackSetName() { return stackSetName; }
    public void setStackSetName(String stackSetName) { this.stackSetName = stackSetName; }
    public String getAction() { return action; }
    public void setAction(String action) { this.action = action; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Instant getCreationTimestamp() { return creationTimestamp; }
    public void setCreationTimestamp(Instant creationTimestamp) { this.creationTimestamp = creationTimestamp; }
    public Instant getEndTimestamp() { return endTimestamp; }
    public void setEndTimestamp(Instant endTimestamp) { this.endTimestamp = endTimestamp; }
    public StackSetOperationPreferences getOperationPreferences() { return operationPreferences; }
    public void setOperationPreferences(StackSetOperationPreferences operationPreferences) {
        this.operationPreferences = operationPreferences;
    }
    public String getRequestDigest() { return requestDigest; }
    public void setRequestDigest(String requestDigest) { this.requestDigest = requestDigest; }

    public String getStackSetId() { return stackSetId; }
    public void setStackSetId(String stackSetId) { this.stackSetId = stackSetId; }

    public Boolean getRetainStacks() { return retainStacks; }
    public void setRetainStacks(Boolean retainStacks) { this.retainStacks = retainStacks; }

    public List<StackSetOperationResult> getResults() { return results; }
    public void setResults(List<StackSetOperationResult> results) { this.results = results; }
}
