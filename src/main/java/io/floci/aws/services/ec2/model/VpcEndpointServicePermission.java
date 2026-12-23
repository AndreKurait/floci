package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** One principal allowed to connect to a VPC endpoint service, with its {@code principalType}. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class VpcEndpointServicePermission {

    private String principal;
    private String principalType;
    private String servicePermissionId;

    public VpcEndpointServicePermission() {}

    public VpcEndpointServicePermission(String principal, String principalType) {
        this.principal = principal;
        this.principalType = principalType;
    }

    public VpcEndpointServicePermission(String principal, String principalType, String servicePermissionId) {
        this(principal, principalType);
        this.servicePermissionId = servicePermissionId;
    }

    public String getPrincipal() { return principal; }
    public void setPrincipal(String principal) { this.principal = principal; }

    public String getPrincipalType() { return principalType; }
    public void setPrincipalType(String principalType) { this.principalType = principalType; }

    public String getServicePermissionId() { return servicePermissionId; }
    public void setServicePermissionId(String servicePermissionId) { this.servicePermissionId = servicePermissionId; }

    /** Older typed permission lists have no id; their public view uses a stable service-local id. */
    public String permissionId(String serviceId) {
        return servicePermissionId != null ? servicePermissionId
                : "vpce-svc-perm-" + UUID.nameUUIDFromBytes((serviceId + ":" + principal)
                        .getBytes(StandardCharsets.UTF_8)).toString().replace("-", "").substring(0, 17);
    }
}
