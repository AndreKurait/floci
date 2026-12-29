package io.floci.aws.services.dynamodb.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * The resource-based policy of one stream of a table. The policy is null when none is attached, and
 * the revision id outlives a delete so the next policy never reuses it.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class StreamResourcePolicy {

    private String policy;
    private String revisionId;
    /** The unique id of each role, user and role session the policy names, by the ARN it names it by. */
    private Map<String, String> principalIds;

    public StreamResourcePolicy() {
    }

    public StreamResourcePolicy(String policy, String revisionId, Map<String, String> principalIds) {
        this.policy = policy;
        this.revisionId = revisionId;
        this.principalIds = principalIds;
    }

    public String getPolicy() { return policy; }
    public void setPolicy(String policy) { this.policy = policy; }

    public String getRevisionId() { return revisionId; }
    public void setRevisionId(String revisionId) { this.revisionId = revisionId; }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Map<String, String> getPrincipalIds() { return principalIds; }
    public void setPrincipalIds(Map<String, String> principalIds) { this.principalIds = principalIds; }
}
