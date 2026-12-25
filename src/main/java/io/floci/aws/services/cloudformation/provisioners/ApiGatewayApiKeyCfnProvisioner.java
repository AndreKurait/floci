package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.model.ApiKey;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeType;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * CloudFormation provisioning for {@code AWS::ApiGateway::ApiKey}, backed by
 * {@link ApiGatewayService}. {@code Ref} and {@code Fn::GetAtt [Key, APIKeyId]} both yield the key
 * id, matching AWS.
 *
 * <p>CustomerId, Description, Enabled, StageKeys and Tags update in place, and the values the key
 * had are kept on the resource so a failed stack update can put all five back. Name, Value and
 * GenerateDistinctId are createOnly in the registry schema: AWS replaces the key for a change to
 * any of them, and this provisioner has no replacement path, so such a change is reported rather
 * than applied to a key whose value callers already hold.
 *
 * <p>StageKeys, which AWS's page marks deprecated for usage plans, are the stages the key is
 * associated with, stored and returned by the key as {@code restApiId/stageName}. An update makes
 * the key's stages the template's list, with the add and remove patches of UpdateApiKey; a template
 * that drops the property keeps them, as no AWS page says what a drop does. The stages are not
 * checked for existence and take no part in authenticating a request, which usage plans decide.
 */
@ApplicationScoped
public class ApiGatewayApiKeyCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::ApiGateway::ApiKey";
    private static final String NOT_FOUND = "NotFoundException";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** Well under AWS's 1024-character name limit, and in line with the other generated names. */
    private static final int GENERATED_NAME_MAX = 128;

    private final ApiGatewayService apiGatewayService;

    @Inject
    public ApiGatewayApiKeyCfnProvisioner(ApiGatewayService apiGatewayService) {
        this.apiGatewayService = apiGatewayService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(CfnRollback.API_KEY_UPDATE_SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            // An update re-invokes provision with the prior physical id. Creating unconditionally
            // would mint a second key on every update and orphan the first, which then outlives the
            // stack since delete only knows the id recorded last.
            ApiKey existing = apiGatewayService.findApiKey(ctx.region(), ctx.priorPhysicalId()).orElse(null);
            if (existing != null) {
                update(r, existing, props, ctx);
                return;
            }
        }
        create(r, props, ctx);
        if (ctx.isUpdate()) {
            CfnRollback.recordCreatedByUpdate(r, ctx, CfnRollback.API_KEY_UPDATE_SNAPSHOT_ATTR);
        }
    }

    private void create(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = ctx.resolveOptional(props, "Name");
        if (name == null || name.isBlank()) {
            name = ctx.generatePhysicalName(r.getLogicalId(), GENERATED_NAME_MAX, false);
        }
        Map<String, Object> request = new HashMap<>();
        request.put("name", name);
        request.put("description", ctx.resolveOptional(props, "Description"));
        String customerId = ctx.resolveOptional(props, "CustomerId");
        if (customerId != null && !customerId.isBlank()) {
            request.put("customerId", customerId);
        }
        Boolean enabled = ctx.resolveOptionalBoolean(props, "Enabled");
        if (enabled != null) {
            request.put("enabled", enabled);
        }
        Boolean generateDistinctId = ctx.resolveOptionalBoolean(props, "GenerateDistinctId");
        if (generateDistinctId != null) {
            request.put("generateDistinctId", generateDistinctId);
        }
        String value = ctx.resolveOptional(props, "Value");
        if (value != null && !value.isBlank()) {
            request.put("value", value);
        }
        request.put("tags", ctx.resolveTags(props, "Tags"));
        List<Map<String, String>> stageKeys = stageKeys(props, ctx);
        if (stageKeys != null && !stageKeys.isEmpty()) {
            request.put("stageKeys", stageKeys);
        }

        ctx.requireCreate(r, props);
        record(r, apiGatewayService.createApiKey(ctx.region(), request));
    }

    private void update(StackResource r, ApiKey existing, JsonNode props, ProvisionContext ctx) {
        // A template that omits Name keeps whatever name the key was created with, generated or
        // not; only an explicit, different Name is a rename.
        String name = ctx.resolveOptional(props, "Name");
        if (name != null && !name.isBlank()) {
            rejectIfChanged("Name", existing.getName(), name);
        }
        String value = ctx.resolveOptional(props, "Value");
        if (value != null && !value.isBlank()) {
            rejectIfChanged("Value", existing.getValue(), value);
        }
        Boolean requestedDistinct = ctx.resolveOptionalBoolean(props, "GenerateDistinctId");
        if (requestedDistinct != null) {
            boolean existingDistinct = !Objects.equals(existing.getId(), existing.getValue());
            if (requestedDistinct != existingDistinct) {
                throw replacementNotSupported("GenerateDistinctId");
            }
        }

        // Enabled defaults to false when the template omits it, as in the AWS registry schema.
        Boolean enabled = ctx.resolveOptionalBoolean(props, "Enabled");
        List<Map<String, String>> patches = patchesTo(existing, ctx.resolveOptional(props, "CustomerId"),
                ctx.resolveOptional(props, "Description"), enabled != null && enabled);
        List<Map<String, String>> stageKeys = stageKeys(props, ctx);
        if (stageKeys != null) {
            patches.addAll(stagePatchesTo(existing.getStageKeys(), stageNames(stageKeys)));
        }
        if (ctx.changesTagsAlone(r)) {
            patches.clear();
        }
        Map<String, String> desiredTags = ctx.resolveTags(props, "Tags");
        boolean tagsChanged = !ctx.leavesTags(r) && !desiredTags.equals(existing.getTags());
        if (!patches.isEmpty() || tagsChanged) {
            snapshotBeforeUpdate(r, existing, ctx.region());
        }

        // Tags go first: the service refuses a tag change that adds a reserved tag key, and refusing
        // it before the patch leaves the key exactly as the stack last committed it.
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> rollbackUpdate(r), () -> {
            if (tagsChanged) {
                apiGatewayService.replaceApiKeyTags(ctx.region(), existing.getId(), desiredTags);
            }
            if (!patches.isEmpty()) {
                apiGatewayService.updateApiKey(ctx.region(), existing.getId(), patches);
            }
        });
        record(r, existing);
    }

    /**
     * The patches that set the key's customer id, description and enabled flag to the given values,
     * one for each value that differs from the key's. A blank string and no value count as equal.
     */
    private static List<Map<String, String>> patchesTo(ApiKey key, String customerId, String description,
                                                       boolean enabled) {
        List<Map<String, String>> patches = new ArrayList<>();
        if (!Objects.equals(blankToNull(customerId), blankToNull(key.getCustomerId()))) {
            patches.add(patch("/customerId", customerId));
        }
        if (!Objects.equals(blankToNull(description), blankToNull(key.getDescription()))) {
            patches.add(patch("/description", description));
        }
        if (enabled != key.isEnabled()) {
            patches.add(patch("/enabled", Boolean.toString(enabled)));
        }
        return patches;
    }

    /**
     * The template's StageKeys as CreateApiKey takes them, in template order and without repeats; null
     * when the template leaves the property out, including through {@code AWS::NoValue}. An entry
     * needs both members, as a stage is named by the API and its name.
     */
    private static List<Map<String, String>> stageKeys(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("StageKeys")) {
            return null;
        }
        JsonNode resolved = ctx.engine().resolveNodeOmittingNoValue(props.get("StageKeys"));
        if (resolved == null || resolved.isNull() || resolved.isMissingNode()) {
            return null;
        }
        CfnPropertyTypes.requireType("StageKeys", resolved, JsonNodeType.ARRAY);
        Set<String> seen = new LinkedHashSet<>();
        List<Map<String, String>> stageKeys = new ArrayList<>();
        for (int i = 0; i < resolved.size(); i++) {
            JsonNode entry = resolved.get(i);
            // Template validation names a list entry by its index.
            CfnPropertyTypes.requireType(String.valueOf(i), entry, JsonNodeType.OBJECT);
            String restApiId = blankToNull(ctx.engine().resolve(entry.path("RestApiId")));
            String stageName = blankToNull(ctx.engine().resolve(entry.path("StageName")));
            if (restApiId == null || stageName == null) {
                throw new AwsException("ValidationError",
                        "Every StageKeys entry of an API key needs both RestApiId and StageName.", 400);
            }
            if (seen.add(restApiId + "/" + stageName)) {
                Map<String, String> stageKey = new HashMap<>();
                stageKey.put("restApiId", restApiId);
                stageKey.put("stageName", stageName);
                stageKeys.add(stageKey);
            }
        }
        return stageKeys;
    }

    private static List<String> stageNames(List<Map<String, String>> stageKeys) {
        List<String> names = new ArrayList<>();
        for (Map<String, String> stageKey : stageKeys) {
            names.add(stageKey.get("restApiId") + "/" + stageKey.get("stageName"));
        }
        return names;
    }

    /** The patches that make the stages {@code have} the stages {@code want}: a remove and an add for each one that differs. */
    private static List<Map<String, String>> stagePatchesTo(List<String> have, List<String> want) {
        List<Map<String, String>> patches = new ArrayList<>();
        for (String stage : have) {
            if (!want.contains(stage)) {
                patches.add(stagePatch("remove", stage));
            }
        }
        for (String stage : want) {
            if (!have.contains(stage)) {
                patches.add(stagePatch("add", stage));
            }
        }
        return patches;
    }

    private static Map<String, String> stagePatch(String op, String stage) {
        Map<String, String> patch = new HashMap<>();
        patch.put("op", op);
        patch.put("path", "/stages");
        patch.put("value", stage);
        return patch;
    }

    /**
     * Keeps the customer id, description, enabled flag, stages and tags the key has before an in-place
     * update changes them, so {@link #rollbackUpdate} can put them back. Written as text before the
     * first mutating call, because the service updates the stored key object in place.
     */
    private static void snapshotBeforeUpdate(StackResource r, ApiKey existing, String region) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("id", existing.getId());
        snapshot.put("customerId", existing.getCustomerId());
        snapshot.put("description", existing.getDescription());
        snapshot.put("enabled", existing.isEnabled());
        ArrayNode stages = snapshot.putArray("stageKeys");
        existing.getStageKeys().forEach(stages::add);
        ObjectNode tags = snapshot.putObject("tags");
        existing.getTags().forEach(tags::put);
        r.getAttributes().put(CfnRollback.API_KEY_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    private static void record(StackResource r, ApiKey key) {
        r.setPhysicalId(key.getId());
        r.getAttributes().put("APIKeyId", key.getId());
    }

    private static void rejectIfChanged(String property, String existing, String requested) {
        if (!Objects.equals(blankToNull(existing), blankToNull(requested))) {
            throw replacementNotSupported(property);
        }
    }

    private static AwsException replacementNotSupported(String property) {
        return new AwsException("ValidationError",
                "Updating " + property + " requires resource replacement, which is not supported.", 400);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** A null value clears the field, the way a template that drops Description reads on AWS. */
    private static Map<String, String> patch(String path, String value) {
        Map<String, String> op = new HashMap<>();
        op.put("op", "replace");
        op.put("path", path);
        op.put("value", value);
        return op;
    }

    /** Without this the key outlives its stack and keeps authenticating requests. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        CfnDeletes.safeDelete("API key", physicalId,
                () -> apiGatewayService.deleteApiKey(region, physicalId), NOT_FOUND);
    }

    /**
     * Undoes the update from the snapshot on the resource, and is also the in-place undo
     * {@code update} hands to {@link CfnRollback#guarded}. A key the update created is removed by
     * {@link CfnRollback#undoCreatedByUpdate}. Otherwise the customer id, description, enabled flag,
     * stages and tags are put back, writing only the values where the live key differs from the snapshot,
     * so an update that failed before it changed anything writes nothing. With no snapshot on the
     * resource the update changed nothing, since every mutating call is preceded by the snapshot or
     * followed by the creation record, so there is nothing to undo.
     * A key deleted since the update fails the rollback with NotFoundException, and the stack
     * reports the rollback as failed.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        // The snapshot is spent only once the restore succeeded: a restore that throws leaves it in
        // place for the next attempt instead of reporting a rollback that never happened.
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.API_KEY_UPDATE_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return true;
        }
        if (CfnRollback.undoCreatedByUpdate(resource, snapshot, CfnRollback.API_KEY_UPDATE_SNAPSHOT_ATTR,
                "APIKeyId", (createdId, region) -> delete(TYPE, createdId, region))) {
            return true;
        }
        String region = JsonNodes.asText(snapshot.path("region"));
        String id = JsonNodes.asText(snapshot.path("id"));
        ApiKey live = apiGatewayService.getApiKey(region, id);
        Map<String, String> tags = new HashMap<>();
        snapshot.path("tags").properties().iterator().forEachRemaining(tag -> tags.put(tag.getKey(), JsonNodes.asText(tag.getValue())));
        if (!tags.equals(live.getTags())) {
            apiGatewayService.restoreApiKeyTags(region, id, tags);
        }
        List<Map<String, String>> patches = patchesTo(live, CfnRollback.snapshotText(snapshot, "customerId"),
                CfnRollback.snapshotText(snapshot, "description"), JsonNodes.asBoolean(snapshot.path("enabled"), false));
        if (snapshot.has("stageKeys")) {
            List<String> stages = new ArrayList<>();
            snapshot.path("stageKeys").forEach(stage -> stages.add(JsonNodes.asText(stage)));
            patches.addAll(stagePatchesTo(live.getStageKeys(), stages));
        }
        if (!patches.isEmpty()) {
            apiGatewayService.updateApiKey(region, id, patches);
        }
        resource.getAttributes().remove(CfnRollback.API_KEY_UPDATE_SNAPSHOT_ATTR);
        return true;
    }
}
