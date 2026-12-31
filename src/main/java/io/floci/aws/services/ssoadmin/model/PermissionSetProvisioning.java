package io.floci.aws.services.ssoadmin.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A provisioning and the role it made. {@code roleId} tells the role of one stored before IAM marked Identity Center's
 * roles, which is marked at startup ({@code SsoLegacyRoleStartupHook}), and an image from before then finds every role
 * by it. A record that an image without it has written back has none.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record PermissionSetProvisioning(String permissionSetArn, String accountId, String status, String roleArn,
                                        @JsonInclude(JsonInclude.Include.NON_NULL) String roleId) {
    public PermissionSetProvisioning(String permissionSetArn, String accountId, String status, String roleArn) {
        this(permissionSetArn, accountId, status, roleArn, null);
    }

    public PermissionSetProvisioning(String permissionSetArn, String accountId, String status) {
        this(permissionSetArn, accountId, status, null, null);
    }
}
