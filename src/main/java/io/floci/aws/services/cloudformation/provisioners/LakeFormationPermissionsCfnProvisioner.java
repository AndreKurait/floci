package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lakeformation.LakeFormationService;
import io.floci.aws.services.lakeformation.model.DataLakePrincipal;
import io.floci.aws.services.lakeformation.model.GrantPermissionsRequest;
import io.floci.aws.services.lakeformation.model.ListPermissionsRequest;
import io.floci.aws.services.lakeformation.model.PrincipalResourcePermissions;
import io.floci.aws.services.lakeformation.model.Resource;
import io.floci.aws.services.lakeformation.model.RevokePermissionsRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Provisions the grants of AWS Lake Formation. A {@code PrincipalPermissions} is all that a principal may do with a
 * resource, whoever granted it; a {@code Permissions} is what its stack granted, beside which others may grant more.
 */
@ApplicationScoped
public class LakeFormationPermissionsCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String PERMISSIONS = "AWS::LakeFormation::Permissions";
    private static final String PRINCIPAL_PERMISSIONS = "AWS::LakeFormation::PrincipalPermissions";
    /** What the stack granted with a {@code Permissions}, by its physical ID, and before the update that runs. */
    private static final String GRANTED_ATTR = "__FlociLakeFormationGranted";
    private static final String BEFORE_UPDATE = "before";

    private final LakeFormationService lakeFormation;

    @Inject
    public LakeFormationPermissionsCfnProvisioner(LakeFormationService lakeFormation) {
        this.lakeFormation = lakeFormation;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(PERMISSIONS, PRINCIPAL_PERMISSIONS);
    }

    @Override
    public String referenceValue(String physicalId) {
        return LakeFormationIds.shown(physicalId);
    }

    @Override
    public String publicPhysicalId(String physicalId) {
        return LakeFormationIds.shown(physicalId);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        record(r, BEFORE_UPDATE, null);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        switch (r.getResourceType()) {
            case PERMISSIONS -> permissions(r, values, creates, ctx);
            case PRINCIPAL_PERMISSIONS -> principalPermissions(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, Map.of(), digest);
    }

    private void permissions(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        List<String> granted = listed(values, "Permissions");
        List<String> grantable = listed(values, "PermissionsWithGrantOption");
        if (creates) {
            ObjectNode resource = structure(values, "Resource");
            rename(resource, "DatabaseResource", "Database");
            rename(resource, "TableResource", "Table");
            rename(resource, "TableWithColumnsResource", "TableWithColumns");
            rename(resource, "DataLocationResource", "DataLocation");
            if (resource.path("DataLocation") instanceof ObjectNode location) {
                rename(location, "S3Resource", "ResourceArn");
            }
            String id = LakeFormationIds.grant(text(values.path("DataLakePrincipal"), "DataLakePrincipalIdentifier"),
                    LakeFormationIds.grantResource(resource), null, UUID.randomUUID().toString());
            grant(id, granted, grantable, region);
            record(r, id, granted);
            r.setPhysicalId(id);
        } else {
            String id = r.getPhysicalId();
            List<String> before = recorded(r, id) == null ? List.of() : recorded(r, id);
            change(r, null, Map.of(), ctx, () -> settleGrant(id, without(before, granted), granted, grantable, region));
            record(r, BEFORE_UPDATE, before);
            record(r, id, granted);
        }
        r.getAttributes().put("Id", LakeFormationIds.shown(r.getPhysicalId()));
    }

    /** AWS replaces it for every change, also one of the permissions alone, which leaves its name as it is. */
    private void principalPermissions(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        List<String> granted = listed(values, "Permissions");
        List<String> grantable = listed(values, "PermissionsWithGrantOption");
        ObjectNode resource = LakeFormationIds.grantResource(values.path("Resource"));
        String id = LakeFormationIds.grant(text(values.path("Principal"), "DataLakePrincipalIdentifier"), resource,
                text(values, "Catalog"), null);
        if (creates && !id.equals(ctx.priorPhysicalId())) {
            boolean columns = resource.hasNonNull("TableWithColumns")
                    || resource.hasNonNull("Table") && granted.contains("SELECT");
            if (columns && !heldGrant(id, region).getPermissions().isEmpty()) {
                throw CfnExceptions.alreadyExists(r.getResourceType(), LakeFormationIds.shown(id));
            }
            grant(id, granted, grantable, region);
            r.setPhysicalId(id);
        } else {
            r.setPhysicalId(id);
            change(r, null, Map.of(), ctx, () -> settleGrant(id,
                    without(heldGrant(id, region).getPermissions(), granted), granted, grantable, region));
        }
        r.getAttributes().put("PrincipalIdentifier",
                LakeFormationIds.principal(LakeFormationIds.parts(id)).toString());
        r.getAttributes().put("ResourceIdentifier", resource.toString());
    }

    /**
     * Revokes {@code dropped} and grants {@code granted}. A permission loses its grant option by being revoked and
     * granted again, so the principal is without it for a moment, and never has more than before or after.
     */
    private void settleGrant(String id, List<String> dropped, List<String> granted, List<String> grantable,
                             String region) {
        List<String> notGrantable = without(heldGrant(id, region).getPermissionsWithGrantOption(), grantable).stream()
                .filter(granted::contains).toList();
        revoke(id, Stream.concat(dropped.stream(), notGrantable.stream()).distinct().toList(), region);
        if (!granted.isEmpty()) {
            grant(id, granted, grantable, region);
        }
    }

    private void grant(String id, List<String> granted, List<String> grantable, String region) {
        JsonNode parts = LakeFormationIds.parts(id);
        GrantPermissionsRequest request = new GrantPermissionsRequest();
        request.setCatalogId(catalog(parts));
        request.setPrincipal(principal(parts));
        request.setResource(resource(parts));
        request.setPermissions(granted);
        request.setPermissionsWithGrantOption(grantable);
        lakeFormation.grantPermissions(region, request);
    }

    private void revoke(String id, List<String> revoked, String region) {
        if (revoked.isEmpty()) {
            return;
        }
        JsonNode parts = LakeFormationIds.parts(id);
        RevokePermissionsRequest request = new RevokePermissionsRequest();
        request.setCatalogId(catalog(parts));
        request.setPrincipal(principal(parts));
        request.setResource(resource(parts));
        request.setPermissions(revoked);
        lakeFormation.revokePermissions(region, request);
    }

    /** What the principal may do with the resource now under no condition, whoever granted it, as a copy. */
    private PrincipalResourcePermissions heldGrant(String id, String region) {
        JsonNode parts = LakeFormationIds.parts(id);
        ListPermissionsRequest request = new ListPermissionsRequest();
        request.setCatalogId(catalog(parts));
        request.setPrincipal(principal(parts));
        request.setResource(resource(parts));
        List<PrincipalResourcePermissions> grants =
                lakeFormation.listPermissions(region, request).getPrincipalResourcePermissions().stream()
                        .filter(grant -> grant.getCondition() == null).toList();
        PrincipalResourcePermissions held = new PrincipalResourcePermissions();
        held.setPermissions(grants.stream().flatMap(grant -> entries(grant.getPermissions())).distinct().toList());
        held.setPermissionsWithGrantOption(grants.stream()
                .flatMap(grant -> entries(grant.getPermissionsWithGrantOption())).distinct().toList());
        return held;
    }

    private static Stream<String> entries(List<String> list) {
        return list == null ? Stream.empty() : list.stream();
    }

    private static DataLakePrincipal principal(JsonNode parts) {
        return MAPPER.convertValue(LakeFormationIds.principal(parts), DataLakePrincipal.class);
    }

    private static Resource resource(JsonNode parts) {
        return MAPPER.convertValue(parts.path(1), Resource.class);
    }

    private static String catalog(JsonNode parts) {
        return JsonNodes.asText(parts.path(2), null);
    }

    private static List<String> listed(JsonNode values, String name) {
        List<String> listed = texts(values, name);
        return listed == null ? List.of() : listed;
    }

    private static List<String> without(List<String> list, List<String> others) {
        return list.stream().filter(entry -> !others.contains(entry)).toList();
    }

    /** Null when nothing is recorded for the ID. */
    private static List<String> recorded(StackResource r, String id) {
        return texts(records(r), id);
    }

    private static void record(StackResource r, String id, List<String> granted) {
        ObjectNode records = records(r);
        if (granted == null) {
            records.remove(id);
        } else {
            records.set(id, MAPPER.valueToTree(granted));
        }
        if (records.isEmpty()) {
            r.getAttributes().remove(GRANTED_ATTR);
        } else {
            r.getAttributes().put(GRANTED_ATTR, records.toString());
        }
    }

    private static ObjectNode records(StackResource r) {
        String records = r.getAttributes().get(GRANTED_ATTR);
        return records == null ? MAPPER.createObjectNode() : (ObjectNode) MAPPER.readTree(records);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        PrincipalResourcePermissions held = heldGrant(physicalId, region);
        return Map.of("permissions", held.getPermissions(), "grantable", held.getPermissionsWithGrantOption());
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        List<String> before = listed(held, "permissions");
        settleGrant(physicalId, without(heldGrant(physicalId, region).getPermissions(), before), before,
                listed(held, "grantable"), region);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return Map.of();
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        throw new UnsupportedOperationException("A grant has no tags");
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        throw new UnsupportedOperationException("A grant has no tags");
    }

    /** Revokes what the stack granted, or, as AWS does for a {@code PrincipalPermissions}, all there is. */
    @Override
    void deleteOwned(StackResource owner, String resourceType, String physicalId, String region) {
        List<String> granted = recorded(owner, physicalId);
        revoke(physicalId, granted != null ? granted : heldGrant(physicalId, region).getPermissions(), region);
        record(owner, physicalId, null);
    }

    @Override
    public void delete(StackResource resource, String region) {
        deleteOwned(resource, resource.getResourceType(), resource.getPhysicalId(), region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        revoke(physicalId, heldGrant(physicalId, region).getPermissions(), region);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        boolean undone = undoUpdate(resource);
        List<String> before = recorded(resource, BEFORE_UPDATE);
        if (before != null) {
            record(resource, resource.getPhysicalId(), before);
            record(resource, BEFORE_UPDATE, null);
        }
        return undone;
    }
}
