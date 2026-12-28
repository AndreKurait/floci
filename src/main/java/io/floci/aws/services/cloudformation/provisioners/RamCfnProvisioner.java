package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ram.RamService;
import io.floci.aws.services.ram.model.ResourceShare;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions resource shares, and the resources and principals that a stack adds to a share on their own. As that lets
 * others use the account's resources, each needs the permission of the direct call.
 */
@ApplicationScoped
public class RamCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String SHARE = "AWS::RAM::ResourceShare";
    private static final String RESOURCE = "AWS::RAM::ResourceAssociation";
    private static final String PRINCIPAL = "AWS::RAM::PrincipalAssociation";
    private static final String ASSOCIATE = "ram:AssociateResourceShare";
    private static final String DISASSOCIATE = "ram:DisassociateResourceShare";
    private static final String SHARED_ATTR = "__FlociSharedByStack";
    private static final String FORMER_ATTR = "__FlociSharedBeforeUpdate";

    private final RamService ram;
    private final RegionResolver regionResolver;
    private final CfnResourceAccess access;

    @Inject
    public RamCfnProvisioner(RamService ram, RegionResolver regionResolver, CfnResourceAccess access) {
        this.ram = ram;
        this.regionResolver = regionResolver;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(SHARE, RESOURCE, PRINCIPAL);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        r.getAttributes().remove(FORMER_ATTR);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case SHARE -> share(r, props, values, tags, creates, ctx);
            case RESOURCE -> association(r, values, text(values, "ResourceArn"), creates, ctx);
            case PRINCIPAL -> association(r, values, text(values, "Principal"), creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void share(StackResource r, JsonNode props, JsonNode values, Map<String, String> tags, boolean creates,
                       ProvisionContext ctx) {
        List<String> permissions = listed(values, "PermissionArns");
        requireManaged(permissions);
        String region = ctx.region();
        String name = text(values, "Name");
        Boolean external = flag(values, "AllowExternalPrincipals");
        List<String> principals = listed(values, "Principals");
        List<String> resources = listed(values, "ResourceArns");
        String former = r.getAttributes().get(SHARED_ATTR);
        if (creates) {
            boolean allowed = external == null || external;
            ObjectNode request = shared(principals, resources).put("allowExternalPrincipals", allowed);
            permissions.forEach(request.withArray("permissionArns")::add);
            tags.forEach((key, value) -> request.withArray("tags").addObject().put("key", key).put("value", value));
            ctx.requireCall(r, "ram:CreateResourceShare", request);
            r.setPhysicalId(ram.createResourceShare(name, principals, resources, allowed, region, account())
                    .getResourceShareArn());
            if (!tags.isEmpty()) {
                tag(r.getPhysicalId(), tags, region);
            }
        } else {
            // Associations of their own may have added others to the share: those stay.
            JsonNode before = MAPPER.readTree(former);
            ResourceShare now = find(r.getPhysicalId(), region);
            // What the update leaves is not written again: it may have been changed outside the stack since.
            String newName = ctx.leaves(SHARE, props, "Name") ? now.getName() : name;
            Boolean newExternal = ctx.leaves(SHARE, props, "AllowExternalPrincipals") ? null : external;
            boolean leavesPrincipals = ctx.leaves(SHARE, props, "Principals");
            boolean leavesResources = ctx.leaves(SHARE, props, "ResourceArns");
            List<String> formerPrincipals = leavesPrincipals ? List.of()
                    : without(listed(before, "principals"), principals);
            List<String> formerResources = leavesResources ? List.of()
                    : without(listed(before, "resourceArns"), resources);
            List<String> newPrincipals = leavesPrincipals ? List.of() : without(principals, now.getPrincipals());
            List<String> newResources = leavesResources ? List.of() : without(resources, now.getResourceArns());
            requireUpdate(r, now, newName, newExternal, ctx);
            requireEach(r, DISASSOCIATE, ASSOCIATE, formerPrincipals, formerResources, ctx);
            requireEach(r, ASSOCIATE, DISASSOCIATE, newPrincipals, newResources, ctx);
            change(r, r.getPhysicalId(), tags, ctx, () -> become(r.getPhysicalId(), newName, newExternal,
                    formerPrincipals, newPrincipals, formerResources, newResources, region));
            principals = leavesPrincipals ? listed(before, "principals") : principals;
            resources = leavesResources ? listed(before, "resourceArns") : resources;
        }
        if (former != null) {
            r.getAttributes().put(FORMER_ATTR, former);
        }
        r.getAttributes().put(SHARED_ATTR, shared(principals, resources).toString());
        ResourceShare share = find(r.getPhysicalId(), region);
        r.getAttributes().put("Arn", r.getPhysicalId());
        r.getAttributes().put("Status", share.getStatus());
        r.getAttributes().put("FeatureSet", "STANDARD");
        r.getAttributes().put("OwningAccountId", share.getOwningAccountId());
        r.getAttributes().put("CreationTime", share.getCreationTime().toString());
        r.getAttributes().put("LastUpdatedTime", share.getLastUpdatedTime().toString());
    }

    private static void requireUpdate(StackResource r, ResourceShare share, String name, Boolean external,
                                      ProvisionContext ctx) {
        if (!name.equals(share.getName()) || external != null && external != share.isAllowExternalPrincipals()) {
            ObjectNode request = request(r.getPhysicalId(), List.of(), List.of());
            ObjectNode undo = request.deepCopy();
            if (external != null) {
                request.put("allowExternalPrincipals", external);
                undo.put("allowExternalPrincipals", share.isAllowExternalPrincipals());
            }
            ctx.requireUpdateCall(r, "ram:UpdateResourceShare", request);
            ctx.undoneBy(r, "ram:UpdateResourceShare", undo);
        }
    }

    private static void requireEach(StackResource r, String operation, String undo, List<String> principals,
                                    List<String> resources, ProvisionContext ctx) {
        if (!principals.isEmpty() || !resources.isEmpty()) {
            ObjectNode request = request(r.getPhysicalId(), principals, resources);
            ctx.requireUpdateCall(r, operation, request);
            ctx.undoneBy(r, undo, request);
        }
    }

    private static ObjectNode request(String share, List<String> principals, List<String> resources) {
        return shared(principals, resources).put("resourceShareArn", share);
    }

    private static ObjectNode shared(List<String> principals, List<String> resources) {
        ObjectNode shared = MAPPER.createObjectNode();
        principals.forEach(shared.putArray("principals")::add);
        resources.forEach(shared.putArray("resourceArns")::add);
        return shared;
    }

    /**
     * Refuses a permission that an account made: Floci has none, and a share without it would allow more than the
     * template says.
     */
    private static void requireManaged(List<String> permissions) {
        for (String permission : permissions) {
            if (!RamService.isManagedPermission(permission)) {
                throw new AwsException("UnknownResourceException", "The permission " + permission
                        + " does not exist: Floci has only the managed permissions of AWS RAM.", 400);
            }
        }
    }

    /** Takes away before it adds, so that no principal of the former share sees a resource of the new one. */
    private void become(String arn, String name, Boolean external, List<String> formerPrincipals,
                        List<String> principals, List<String> formerResources, List<String> resources, String region) {
        ram.disassociateResourceShare(arn, formerResources, formerPrincipals, account(), region);
        ram.updateResourceShare(arn, name, external, account(), region);
        ram.associateResourceShare(arn, resources, principals, account(), region);
    }

    private static List<String> listed(JsonNode values, String name) {
        List<String> texts = texts(values, name);
        return texts == null ? List.of() : texts.stream().distinct().toList();
    }

    private static List<String> without(List<String> former, List<String> kept) {
        return former.stream().filter(entry -> !kept.contains(entry)).toList();
    }

    /** Every property of an association replaces it, so there is nothing to change in place. */
    private void association(StackResource r, JsonNode values, String entity, boolean creates, ProvisionContext ctx) {
        String type = r.getResourceType();
        String arn = text(values, "ResourceShareArn");
        if (creates) {
            String region = ctx.region();
            List<String> principals = PRINCIPAL.equals(type) ? List.of(entity) : List.of();
            List<String> resources = RESOURCE.equals(type) ? List.of(entity) : List.of();
            ctx.requireCall(r, ASSOCIATE, request(arn, principals, resources));
            ResourceShare share = find(arn, region);
            if (associated(share, type).contains(entity)) {
                throw CfnExceptions.alreadyExists(type, arn + "|" + entity);
            }
            ram.associateResourceShare(arn, resources, principals, account(), region);
            r.setPhysicalId(arn + "|" + entity);
            String now = find(arn, region).getLastUpdatedTime().toString();
            r.getAttributes().put("CreationTime", now);
            r.getAttributes().put("LastUpdatedTime", now);
        }
        r.getAttributes().put("AssociationType", RESOURCE.equals(type) ? "RESOURCE" : "PRINCIPAL");
        r.getAttributes().put("Status", "ASSOCIATED");
    }

    private static List<String> associated(ResourceShare share, String type) {
        return RESOURCE.equals(type) ? share.getResourceArns() : share.getPrincipals();
    }

    private ResourceShare find(String arn, String region) {
        return ram.getResourceShares(account(), "SELF", region).stream()
                .filter(share -> share.getResourceShareArn().equals(arn) && !"DELETED".equals(share.getStatus()))
                .findFirst().orElseThrow(() -> new AwsException("UnknownResourceException",
                        "ResourceShare " + arn + " does not exist.", 400));
    }

    private String account() {
        return regionResolver.getAccountId();
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            String[] parts = physicalId.split("\\|", 2);
            String share = find(parts[0], region).getResourceShareArn();
            if (SHARE.equals(resourceType)) {
                access.require("ram:DeleteResourceShare", request(share, List.of(), List.of()), region);
                ram.deleteResourceShare(share, account(), region);
            } else {
                List<String> principals = PRINCIPAL.equals(resourceType) ? List.of(parts[1]) : List.of();
                List<String> resources = RESOURCE.equals(resourceType) ? List.of(parts[1]) : List.of();
                access.require(DISASSOCIATE, request(share, principals, resources), region);
                ram.disassociateResourceShare(share, resources, principals, account(), region);
            }
        }, "UnknownResourceException");
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return find(physicalId, region);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        ram.restoreResourceShare(physicalId, text(held, "name"),
                Boolean.TRUE.equals(flag(held, "allowExternalPrincipals")),
                listed(held, "principals"), listed(held, "resourceArns"), account(), region);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return ram.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        ram.tagResource(arn, tags, account(), region);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ram.untagResource(arn, keys, account(), region);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        String former = resource.getAttributes().remove(FORMER_ATTR);
        boolean undone = undoUpdate(resource);
        if (former != null) {
            resource.getAttributes().put(SHARED_ATTR, former);
        }
        return undone;
    }
}
