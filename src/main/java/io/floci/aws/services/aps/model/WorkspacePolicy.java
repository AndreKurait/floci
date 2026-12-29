package io.floci.aws.services.aps.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** A workspace's resource-based policy: the document as the client sent it, and the revision it is. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class WorkspacePolicy {

    private String workspaceId;
    private String policyDocument;
    private String revisionId;
    private String status;

    public WorkspacePolicy() {
    }

    /** This policy at its revision, its document given as {@code policyDocument}. */
    public WorkspacePolicy withPolicyDocument(String policyDocument) {
        WorkspacePolicy copy = new WorkspacePolicy();
        copy.workspaceId = workspaceId;
        copy.policyDocument = policyDocument;
        copy.revisionId = revisionId;
        copy.status = status;
        return copy;
    }

    public String getWorkspaceId() { return workspaceId; }
    public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }

    public String getPolicyDocument() { return policyDocument; }
    public void setPolicyDocument(String policyDocument) { this.policyDocument = policyDocument; }

    public String getRevisionId() { return revisionId; }
    public void setRevisionId(String revisionId) { this.revisionId = revisionId; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
}
