package io.floci.aws.services.ssoadmin.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The role's ID tells the role of a provisioning stored before IAM marked the roles Identity Center makes, and an
 * image from before then finds every role by it.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record PermissionSetProvisioning(String permissionSetArn, String accountId, String status,
                                       String roleArn, String roleId) {
    public PermissionSetProvisioning(String permissionSetArn, String accountId, String status) {
        this(permissionSetArn, accountId, status, null, null);
    }
}
