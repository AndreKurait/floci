package io.floci.aws.services.cloudwatch.logs.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.HashMap;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class LogGroup {

    private String logGroupName;
    private String logGroupClass = "STANDARD";
    private long createdTime;
    private Integer retentionInDays;
    private boolean deletionProtectionEnabled;
    private boolean bearerTokenAuthenticationEnabled;
    private String kmsKeyId;
    private String fieldIndexPolicy;
    private long fieldIndexPolicyUpdated;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String dataProtectionPolicy;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Long dataProtectionPolicyUpdated;
    private volatile Map<String, String> tags = new HashMap<>();

    public LogGroup() {}

    public String getLogGroupName() { return logGroupName; }
    public void setLogGroupName(String logGroupName) { this.logGroupName = logGroupName; }

    public String getLogGroupClass() { return logGroupClass; }
    public void setLogGroupClass(String logGroupClass) { this.logGroupClass = logGroupClass; }

    public long getCreatedTime() { return createdTime; }
    public void setCreatedTime(long createdTime) { this.createdTime = createdTime; }

    public Integer getRetentionInDays() { return retentionInDays; }
    public void setRetentionInDays(Integer retentionInDays) { this.retentionInDays = retentionInDays; }

    public boolean isDeletionProtectionEnabled() { return deletionProtectionEnabled; }
    public void setDeletionProtectionEnabled(boolean deletionProtectionEnabled) {
        this.deletionProtectionEnabled = deletionProtectionEnabled;
    }

    /** Whether the HTTP ingestion endpoints take a bearer token, a CloudWatch Logs API key, for the group. */
    public boolean isBearerTokenAuthenticationEnabled() { return bearerTokenAuthenticationEnabled; }
    public void setBearerTokenAuthenticationEnabled(boolean bearerTokenAuthenticationEnabled) {
        this.bearerTokenAuthenticationEnabled = bearerTokenAuthenticationEnabled;
    }

    public String getKmsKeyId() { return kmsKeyId; }
    public void setKmsKeyId(String kmsKeyId) { this.kmsKeyId = kmsKeyId; }

    /** The group's own field index policy document as {@code PutIndexPolicy} was given it, or null for none. */
    public String getFieldIndexPolicy() { return fieldIndexPolicy; }
    public void setFieldIndexPolicy(String fieldIndexPolicy) { this.fieldIndexPolicy = fieldIndexPolicy; }

    public long getFieldIndexPolicyUpdated() { return fieldIndexPolicyUpdated; }
    public void setFieldIndexPolicyUpdated(long fieldIndexPolicyUpdated) {
        this.fieldIndexPolicyUpdated = fieldIndexPolicyUpdated;
    }

    /** The group's own data protection policy as {@code PutDataProtectionPolicy} was given it, or null for none. */
    public String getDataProtectionPolicy() { return dataProtectionPolicy; }
    public void setDataProtectionPolicy(String dataProtectionPolicy) {
        this.dataProtectionPolicy = dataProtectionPolicy;
    }

    /** When that policy was last put or taken away, null for a group that never had one. */
    public Long getDataProtectionPolicyUpdated() { return dataProtectionPolicyUpdated; }
    public void setDataProtectionPolicyUpdated(Long dataProtectionPolicyUpdated) {
        this.dataProtectionPolicyUpdated = dataProtectionPolicyUpdated;
    }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }
}
