package io.floci.aws.services.cloudformation.provisioners;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.acmpca.AcmPcaService;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::ACMPCA::Permission} through {@code CreatePermission}. Every property is create-only
 * ("to update, delete the permission and create a new one"), so a change replaces it and the displaced
 * permission is deleted when the update commits. The resource reference documents no return value, so {@code Ref} is an
 * emulator-internal id built from the authority, principal and source account that identify the permission in
 * {@code DeletePermission}.
 */
@ApplicationScoped
public class AcmPcaPermissionCfnProvisioner implements CfnResourceProvisioner {
    private static final String TYPE = "AWS::ACMPCA::Permission";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AcmPcaService acmPca;
    private final EmulatorConfig config;

    public AcmPcaPermissionCfnProvisioner(AcmPcaService acmPca, EmulatorConfig config) {
        this.acmPca = acmPca;
        this.config = config;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean serviceDisabled() {
        return config != null && !config.services().acmPca().enabled();
    }

    @Override
    public String serviceEnabledFlag() {
        return "floci.services.acm-pca.enabled";
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        String authority = required(ctx, props, "CertificateAuthorityArn");
        String principal = required(ctx, props, "Principal");
        String source = ctx.resolveOptionalWritten(props, "SourceAccount");
        Map<String, String> attributesBefore = Map.copyOf(resource.getAttributes());
        ObjectNode request = MAPPER.createObjectNode()
                .put("CertificateAuthorityArn", authority).put("Principal", principal);
        if (source != null) {
            request.put("SourceAccount", source);
        }
        ArrayNode actions = request.putArray("Actions");
        ctx.resolveStringList(props, "Actions").forEach(actions::add);
        String id = AcmPcaService.permissionId(authority, principal, source);
        // An update that changes a create-only property creates again; the service refuses a permission that
        // already exists, as it does on AWS, where such a change must delete the resource before re-creating it.
        boolean unchanged = ctx.isUpdate() && id.equals(ctx.priorPhysicalId())
                && !ctx.changes(TYPE, props).requiresReplacement();
        if (!unchanged) {
            acmPca.createPermission(request, ctx.region());
        }
        resource.setPhysicalId(id);
        ReplacementCleanup.record(resource, ctx, attributesBefore);
    }

    private static String required(ProvisionContext ctx, JsonNode props, String name) {
        String value = ctx.resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", TYPE + " requires " + name, 400);
        }
        return value;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String[] parts = AcmPcaService.parsePermissionId(physicalId);
        if (parts == null) {
            return;
        }
        ObjectNode request = MAPPER.createObjectNode()
                .put("CertificateAuthorityArn", parts[0]).put("Principal", parts[1]);
        if (parts[2] != null) {
            request.put("SourceAccount", parts[2]);
        }
        CfnDeletes.safeDelete("certificate authority permission", physicalId,
                () -> acmPca.deletePermission(request, region), "ResourceNotFoundException");
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        ReplacementCleanup.mergeDisplaced(previous, attempted);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        ReplacementCleanup.rollback(resource, this::delete);
        return true;
    }
}
