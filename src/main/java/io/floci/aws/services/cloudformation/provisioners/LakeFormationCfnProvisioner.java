package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lakeformation.LakeFormationService;
import io.floci.aws.services.lakeformation.model.AddLFTagsToResourceRequest;
import io.floci.aws.services.lakeformation.model.CreateLFTagRequest;
import io.floci.aws.services.lakeformation.model.DataLakeSettings;
import io.floci.aws.services.lakeformation.model.DeleteLFTagRequest;
import io.floci.aws.services.lakeformation.model.DeregisterResourceRequest;
import io.floci.aws.services.lakeformation.model.DescribeResourceRequest;
import io.floci.aws.services.lakeformation.model.GetLFTagRequest;
import io.floci.aws.services.lakeformation.model.LFTagPair;
import io.floci.aws.services.lakeformation.model.PutDataLakeSettingsRequest;
import io.floci.aws.services.lakeformation.model.RegisterResourceRequest;
import io.floci.aws.services.lakeformation.model.RemoveLFTagsFromResourceRequest;
import io.floci.aws.services.lakeformation.model.Resource;
import io.floci.aws.services.lakeformation.model.ResourceInfo;
import io.floci.aws.services.lakeformation.model.UpdateLFTagRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Provisions the settings, locations and LF-Tags of AWS Lake Formation. */
@ApplicationScoped
public class LakeFormationCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String SETTINGS = "AWS::LakeFormation::DataLakeSettings";
    private static final String LOCATION = "AWS::LakeFormation::Resource";
    private static final String TAG = "AWS::LakeFormation::Tag";
    private static final String ASSOCIATION = "AWS::LakeFormation::TagAssociation";
    private static final String ADD_TAGS = "lakeformation:AddLFTagsToResource";
    private static final String REMOVE_TAGS = "lakeformation:RemoveLFTagsFromResource";
    /** What the stack added to the account's settings, which is what its delete takes off again. */
    private static final String ADDED_ATTR = "__FlociLakeFormationAdded";
    private static final String BEFORE_UPDATE_ATTR = "__FlociLakeFormationAddedBefore";
    private static final List<String> SETTING_LISTS = List.of("DataLakeAdmins", "ReadOnlyAdmins",
            "ExternalDataFilteringAllowList", "AuthorizedSessionTagValueList", "TrustedResourceOwners");
    private static final List<String> SETTING_FLAGS =
            List.of("AllowExternalDataFiltering", "AllowFullTableExternalDataAccess");

    private final LakeFormationService lakeFormation;
    private final CfnResourceAccess access;

    @Inject
    public LakeFormationCfnProvisioner(LakeFormationService lakeFormation, CfnResourceAccess access) {
        this.lakeFormation = lakeFormation;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(SETTINGS, LOCATION, TAG, ASSOCIATION);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        String catalog = properties.text("CatalogId");
        if (!TAG.equals(resourceType) || catalog == null && properties.has("CatalogId")) {
            return Optional.empty();
        }
        return properties.identifying(id -> {
            GetLFTagRequest request = new GetLFTagRequest();
            request.setCatalogId(catalog);
            request.setTagKey(id.getFirst());
            return lakeFormation.getLFTag(region, request) != null;
        });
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
        r.getAttributes().remove(BEFORE_UPDATE_ATTR);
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
            case SETTINGS -> settings(r, values, creates, ctx);
            case LOCATION -> location(r, values, creates, ctx);
            case TAG -> lfTag(r, values, creates, ctx);
            case ASSOCIATION -> association(r, values, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, Map.of(), digest);
    }

    /** The account always has settings, so a create changes them, and its rollback puts them back. */
    private void settings(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode wanted = take(values, "Admins", "ReadOnlyAdmins", "ExternalDataFilteringAllowList",
                "AuthorizedSessionTagValueList", "TrustedResourceOwners", "AllowExternalDataFiltering",
                "AllowFullTableExternalDataAccess", "CreateDatabaseDefaultPermissions",
                "CreateTableDefaultPermissions", "Parameters");
        rename(wanted, "Admins", "DataLakeAdmins");
        boolean replaces = "REPLACE".equals(text(values, "MutationType"));
        String unique = creates ? UUID.randomUUID().toString() : r.getAttributes().get("UniqueId");
        ObjectNode added = creates ? MAPPER.createObjectNode() : added(r, ADDED_ATTR);
        ObjectNode others = without(storedSettings(region), added);
        Runnable write = () -> putSettings(replaces ? wanted : merged(others, wanted), region);
        if (creates) {
            r.setPhysicalId(ctx.accountId() + "|" + unique);
            takeOver(r, null, Map.of(), ctx, write);
        } else {
            change(r, null, Map.of(), ctx, write);
            r.getAttributes().put(BEFORE_UPDATE_ATTR, added.toString());
        }
        r.getAttributes().put(ADDED_ATTR, (replaces ? wanted : without(wanted, others)).toString());
        r.getAttributes().put("CatalogId", ctx.accountId());
        r.getAttributes().put("UniqueId", unique);
    }

    /** {@code settings} without the list entries that {@code others} has too, and what it allows as well. */
    private static ObjectNode without(ObjectNode settings, ObjectNode others) {
        ObjectNode rest = settings.deepCopy();
        SETTING_FLAGS.stream().filter(name -> others.path(name).asBoolean(false)).forEach(rest::remove);
        for (String name : SETTING_LISTS) {
            if (rest.path(name) instanceof ArrayNode list) {
                List<JsonNode> taken = others.path(name).valueStream().toList();
                ArrayNode left = MAPPER.createArrayNode();
                list.valueStream().filter(entry -> !taken.contains(entry)).forEach(left::add);
                rest.set(name, left);
            }
        }
        return rest;
    }

    /** What {@code APPEND} makes of the settings {@code others}: its lists grow, a single value is the new one. */
    private static ObjectNode merged(ObjectNode others, ObjectNode wanted) {
        ObjectNode merged = others.deepCopy();
        wanted.properties().forEach(setting -> {
            JsonNode there = merged.path(setting.getKey());
            if (SETTING_LISTS.contains(setting.getKey()) && there instanceof ArrayNode list) {
                List<JsonNode> held = list.valueStream().toList();
                setting.getValue().valueStream().filter(entry -> !held.contains(entry)).forEach(list::add);
            } else if ("Parameters".equals(setting.getKey()) && there instanceof ObjectNode parameters) {
                parameters.setAll((ObjectNode) setting.getValue());
            } else {
                merged.set(setting.getKey(), setting.getValue());
            }
        });
        return merged;
    }

    private ObjectNode storedSettings(String region) {
        return lakeFormation.storedDataLakeSettings(region).<ObjectNode>map(MAPPER::valueToTree)
                .orElseGet(MAPPER::createObjectNode);
    }

    private void putSettings(ObjectNode settings, String region) {
        PutDataLakeSettingsRequest request = new PutDataLakeSettingsRequest();
        request.setDataLakeSettings(MAPPER.convertValue(settings, DataLakeSettings.class));
        lakeFormation.putDataLakeSettings(region, request);
    }

    private static ObjectNode added(StackResource r, String attribute) {
        String added = r.getAttributes().get(attribute);
        return added == null ? MAPPER.createObjectNode() : (ObjectNode) MAPPER.readTree(added);
    }

    private void location(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        RegisterResourceRequest request = MAPPER.convertValue(take(values, "ResourceArn", "RoleArn",
                "UseServiceLinkedRole", "HybridAccessEnabled", "WithFederation"), RegisterResourceRequest.class);
        String arn = request.getResourceArn();
        if (creates) {
            requirePassed(request.getRoleArn(), region);
            create(LOCATION, arn, "AlreadyExistsException", () -> lakeFormation.registerResource(region, request));
            r.setPhysicalId(arn);
        } else {
            if (!Objects.equals(request.getRoleArn(), registered(arn, region).getRoleArn())) {
                requirePassed(request.getRoleArn(), region);
            }
            change(r, null, Map.of(), ctx, () -> lakeFormation.reregisterResource(region, request));
        }
        r.getAttributes().put("Id", arn);
    }

    /** The stack's caller hands Lake Formation {@code role}, for which AWS's handler asks {@code iam:PassRole}. */
    private void requirePassed(String role, String region) {
        if (role != null && access.enforces()) {
            access.requireAllowed("iam:PassRole", role,
                    Map.of("iam:PassedToService", List.of(ServicePrincipals.of("lakeformation"))), region);
        }
    }

    private ResourceInfo registered(String arn, String region) {
        DescribeResourceRequest request = new DescribeResourceRequest();
        request.setResourceArn(arn);
        return lakeFormation.describeResource(region, request).getResourceInfo();
    }

    private void lfTag(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        List<String> wanted = texts(values, "TagValues");
        if (creates) {
            CreateLFTagRequest request = new CreateLFTagRequest();
            request.setCatalogId(text(values, "CatalogId"));
            request.setTagKey(text(values, "TagKey"));
            request.setTagValues(wanted);
            create(TAG, request.getTagKey(), "AlreadyExistsException",
                    () -> lakeFormation.createLFTag(region, request));
            r.setPhysicalId(LakeFormationIds.tag(request.getTagKey(), request.getCatalogId()));
        } else {
            change(r, null, Map.of(), ctx, () -> setTagValues(r.getPhysicalId(), wanted, region));
        }
    }

    private void setTagValues(String physicalId, List<String> wanted, String region) {
        List<String> now = tagValues(physicalId, region);
        JsonNode parts = LakeFormationIds.parts(physicalId);
        UpdateLFTagRequest request = new UpdateLFTagRequest();
        request.setCatalogId(JsonNodes.asText(parts.path(1), null));
        request.setTagKey(JsonNodes.asText(parts.path(0)));
        request.setTagValuesToAdd(wanted.stream().filter(value -> !now.contains(value)).toList());
        request.setTagValuesToDelete(now.stream().filter(value -> !wanted.contains(value)).toList());
        lakeFormation.updateLFTag(region, request);
    }

    private List<String> tagValues(String physicalId, String region) {
        JsonNode parts = LakeFormationIds.parts(physicalId);
        GetLFTagRequest request = new GetLFTagRequest();
        request.setCatalogId(JsonNodes.asText(parts.path(1), null));
        request.setTagKey(JsonNodes.asText(parts.path(0)));
        List<String> values = lakeFormation.getLFTag(region, request).getTagValues();
        return values == null ? List.of() : List.copyOf(values);
    }

    /**
     * AWS replaces an association for every change. One on the same resource changes that resource's LF-Tags where
     * they are: the ones the new and the old have in common would go with the old one.
     */
    private void association(StackResource r, JsonNode values, ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode resource = LakeFormationIds.associationResource(values.path("Resource"));
        List<LFTagPair> tags = values.path("LFTags").valueStream()
                .map(tag -> MAPPER.convertValue(tag, LFTagPair.class)).toList();
        List<String> keys = tags.stream().map(LFTagPair::getTagKey).toList();
        String id = LakeFormationIds.association(resource, keys);
        if (ctx.isUpdate() && sameResource(ctx.priorPhysicalId(), id)) {
            List<String> dropped = keys(ctx.priorPhysicalId()).stream().filter(key -> !keys.contains(key)).toList();
            List<LFTagPair> held = lakeFormation.resourceLFTags(region, null, tagged(id));
            List<String> heldKeys = held.stream().map(LFTagPair::getTagKey).toList();
            List<LFTagPair> added = tags.stream().filter(tag -> !heldKeys.contains(tag.getTagKey())).toList();
            ctx.requireUpdateCall(r, ADD_TAGS, MAPPER.valueToTree(adding(id, tags)));
            if (!dropped.isEmpty()) {
                ctx.requireUpdateCall(r, REMOVE_TAGS,
                        MAPPER.valueToTree(removing(id, associated(id, dropped, region))));
            }
            if (!added.isEmpty()) {
                ctx.undoneBy(r, REMOVE_TAGS, MAPPER.valueToTree(removing(id, added)));
            }
            if (!held.isEmpty()) {
                ctx.undoneBy(r, ADD_TAGS, MAPPER.valueToTree(adding(id, held)));
            }
            r.setPhysicalId(id);
            takeOver(r, null, Map.of(), ctx, () -> {
                removeTags(id, dropped, region);
                addTags(id, tags, region);
            });
        } else {
            ctx.requireUpdateCall(r, ADD_TAGS, MAPPER.valueToTree(adding(id, tags)));
            addTags(id, tags, region);
            r.setPhysicalId(id);
        }
        JsonNode parts = LakeFormationIds.parts(id);
        r.getAttributes().put("ResourceIdentifier", parts.path(0).toString());
        r.getAttributes().put("TagsIdentifier", LakeFormationIds.tags(parts).toString());
    }

    private static boolean sameResource(String physicalId, String other) {
        return LakeFormationIds.parts(physicalId).path(0).equals(LakeFormationIds.parts(other).path(0));
    }

    private static List<String> keys(String physicalId) {
        return LakeFormationIds.parts(physicalId).path(1).valueStream().map(JsonNodes::asText).toList();
    }

    private static Resource tagged(String physicalId) {
        return MAPPER.convertValue(LakeFormationIds.parts(physicalId).path(0), Resource.class);
    }

    private static AddLFTagsToResourceRequest adding(String physicalId, List<LFTagPair> tags) {
        AddLFTagsToResourceRequest request = new AddLFTagsToResourceRequest();
        request.setResource(tagged(physicalId));
        request.setLfTags(new ArrayList<>(tags));
        return request;
    }

    private static RemoveLFTagsFromResourceRequest removing(String physicalId, List<LFTagPair> tags) {
        RemoveLFTagsFromResourceRequest request = new RemoveLFTagsFromResourceRequest();
        request.setResource(tagged(physicalId));
        request.setLfTags(tags);
        return request;
    }

    private List<LFTagPair> associated(String physicalId, List<String> keys, String region) {
        return lakeFormation.resourceLFTags(region, null, tagged(physicalId)).stream()
                .filter(tag -> keys.contains(tag.getTagKey())).toList();
    }

    private void addTags(String physicalId, List<LFTagPair> tags, String region) {
        lakeFormation.addLFTagsToResource(region, adding(physicalId, tags));
    }

    private void removeTags(String physicalId, List<String> keys, String region) {
        List<LFTagPair> held = associated(physicalId, keys, region);
        if (!held.isEmpty()) {
            lakeFormation.removeLFTagsFromResource(region, removing(physicalId, held));
        }
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case SETTINGS -> Map.of("settings", lakeFormation.storedDataLakeSettings(region)
                    .<Object>map(settings -> settings).orElse(""));
            case LOCATION -> registered(physicalId, region);
            case TAG -> tagValues(physicalId, region);
            default -> lakeFormation.resourceLFTags(region, null, tagged(physicalId));
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        switch (resourceType) {
            case SETTINGS -> lakeFormation.restoreDataLakeSettings(region, held.path("settings").isObject()
                    ? Optional.of(MAPPER.convertValue(held.path("settings"), DataLakeSettings.class))
                    : Optional.empty());
            case LOCATION -> {
                requireHeld(resourceType, physicalId, region);
                lakeFormation.restoreResource(region, MAPPER.convertValue(held, ResourceInfo.class));
            }
            case TAG -> setTagValues(physicalId, held.valueStream().map(JsonNodes::asText).toList(), region);
            default -> {
                List<LFTagPair> before = held.valueStream()
                        .map(tag -> MAPPER.convertValue(tag, LFTagPair.class)).toList();
                List<String> keys = before.stream().map(LFTagPair::getTagKey).toList();
                removeTags(physicalId, lakeFormation.resourceLFTags(region, null, tagged(physicalId)).stream()
                        .map(LFTagPair::getTagKey).filter(key -> !keys.contains(key)).toList(), region);
                addTags(physicalId, before, region);
            }
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return Map.of();
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        throw new UnsupportedOperationException("Lake Formation has no resource tags");
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        throw new UnsupportedOperationException("Lake Formation has no resource tags");
    }

    @Override
    void deleteOwned(StackResource owner, String resourceType, String physicalId, String region) {
        if (SETTINGS.equals(resourceType)) {
            takeOffAdded(added(owner, ADDED_ATTR), region);
            return;
        }
        boolean stillTagged = ASSOCIATION.equals(resourceType) && !physicalId.equals(owner.getPhysicalId())
                && !CfnResourceDispatcher.isStub(owner.getPhysicalId(), owner.getAttributes())
                && sameResource(physicalId, owner.getPhysicalId());
        if (!stillTagged) {
            delete(resourceType, physicalId, region);
        }
    }

    /** Takes the principals the stack added off the settings, and what it allowed. Default permissions stay. */
    private void takeOffAdded(ObjectNode added, String region) {
        if (lakeFormation.storedDataLakeSettings(region).isEmpty()) {
            return;
        }
        putSettings(without(storedSettings(region), added), region);
    }

    @Override
    public void delete(StackResource resource, String region) {
        deleteOwned(resource, resource.getResourceType(), resource.getPhysicalId(), region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case LOCATION -> {
                    DeregisterResourceRequest request = new DeregisterResourceRequest();
                    request.setResourceArn(physicalId);
                    lakeFormation.deregisterResource(region, request);
                }
                case TAG -> {
                    JsonNode parts = LakeFormationIds.parts(physicalId);
                    DeleteLFTagRequest request = new DeleteLFTagRequest();
                    request.setCatalogId(JsonNodes.asText(parts.path(1), null));
                    request.setTagKey(JsonNodes.asText(parts.path(0)));
                    lakeFormation.deleteLFTag(region, request);
                }
                case ASSOCIATION -> {
                    access.require(REMOVE_TAGS, MAPPER.valueToTree(removing(physicalId,
                            associated(physicalId, keys(physicalId), region))), region);
                    removeTags(physicalId, keys(physicalId), region);
                }
                default -> {
                    // The account's settings are not the stack's to delete: deleteOwned takes off what it added.
                }
            }
        }, "EntityNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        boolean undone = undoUpdate(resource);
        String before = resource.getAttributes().remove(BEFORE_UPDATE_ATTR);
        if (before != null) {
            resource.getAttributes().put(ADDED_ATTR, before);
        }
        return undone;
    }
}
