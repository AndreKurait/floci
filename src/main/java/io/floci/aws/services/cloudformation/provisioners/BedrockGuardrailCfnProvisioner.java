package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.bedrock.BedrockService;
import io.floci.aws.services.bedrock.BedrockTagValidator;
import io.floci.aws.services.bedrock.GuardrailKeyAccess;
import io.floci.aws.services.bedrock.model.Guardrail;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::Bedrock::Guardrail} and {@code AWS::Bedrock::GuardrailVersion}, as far as the stack's service
 * role, or the caller of the operation, may make the same requests of Bedrock ({@link CfnResourceAccess}).
 *
 * <p>A guardrail updates in place with one UpdateGuardrail, which takes the whole guardrail: a property the template
 * drops is gone from the guardrail. A version is a copy of the guardrail that never changes, so both its properties
 * require a new one.
 */
@ApplicationScoped
public class BedrockGuardrailCfnProvisioner implements CfnResourceProvisioner {

    static final String GUARDRAIL = "AWS::Bedrock::Guardrail";
    static final String VERSION = "AWS::Bedrock::GuardrailVersion";
    private static final String SNAPSHOT_ATTR = "__FlociGuardrailUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociGuardrailTagKeys";
    private static final String NOT_FOUND = "ResourceNotFoundException";
    private static final Set<String> FLAGS = Set.of("inputEnabled", "outputEnabled", "enabled");
    private static final Set<String> NUMBERS = Set.of("threshold", "confidenceThreshold");
    private static final ApiShapeConverter.Rules API_NAMES = new ApiShapeConverter.Rules(
            Map.of("GuardrailProfileArn", "guardrailProfileIdentifier"), Set.of(), Set.of(), true);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final BedrockService bedrock;
    private final CfnResourceAccess access;
    private final GuardrailKeyAccess keyAccess;
    private final CfnOperationCaller operationCaller;

    @Inject
    public BedrockGuardrailCfnProvisioner(BedrockService bedrock, CfnResourceAccess access,
                                          GuardrailKeyAccess keyAccess, CfnOperationCaller operationCaller) {
        this.bedrock = bedrock;
        this.access = access;
        this.keyAccess = keyAccess;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(GUARDRAIL, VERSION);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean inPlace = ctx.isUpdate() && !ctx.changes(r.getResourceType(), props).requiresReplacement()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        if (inPlace && !ctx.writes(r.getResourceType(), props)) {
            return;
        }
        switch (r.getResourceType()) {
            case GUARDRAIL -> provisionGuardrail(r, props, inPlace, ctx);
            case VERSION -> provisionVersion(r, props, ctx);
            default -> throw new IllegalStateException(
                    "BedrockGuardrailCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    private void provisionGuardrail(StackResource r, JsonNode props, boolean update, ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = request(props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        ArrayNode tagList = tagList(tags);
        BedrockTagValidator.validate(tagList, "key", "value", "ValidationError", GUARDRAIL + " Tags");
        if (!update) {
            if (!tags.isEmpty()) {
                request.set("tags", tagList);
            }
            access.require("bedrock:CreateGuardrail", request, region);
            keyAccess.requireNamed("CreateGuardrail", operationCaller.caller(region), request, region);
            publish(r, bedrock.createGuardrail(request, region));
            Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
            return;
        }
        Guardrail current = bedrock.getGuardrail(ctx.priorPhysicalId(), null, region);
        String id = current.getGuardrailId();
        // Before the snapshot: a refused update changed nothing, and undoing it would ask for the same right.
        // UpdateGuardrail takes no tags. The guardrail may have been changed outside the stack since.
        boolean leavesGuardrail = ctx.changesTagsAlone(r);
        if (!leavesGuardrail) {
            requireUpdate(id, request, region);
            keyAccess.requireNamed("UpdateGuardrail", operationCaller.caller(region), request, region);
        }
        boolean leavesTags = ctx.leavesTags(r);
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region)
                .put("ownedTagKeys", r.getAttributes().get(TAG_KEYS_ATTR));
        snapshot.set("guardrail", MAPPER.valueToTree(current));
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        CfnRollback.putTagSnapshot(snapshot, r, ctx, Ec2Tags.touched(owned, tags),
                bedrock.listTags(current.getGuardrailArn(), region));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restore(r), () -> {
            Guardrail updated = leavesGuardrail ? current : bedrock.updateGuardrail(id, request, region);
            if (!leavesTags) {
                reconcileTags(updated.getGuardrailArn(), MovedTags.dropped(owned, tags), ctx.givenTags(r, tags),
                        region);
                Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
            }
            publish(r, updated);
        });
    }

    private void provisionVersion(StackResource r, JsonNode props, ProvisionContext ctx) {
        String identifier = ctx.resolveOptional(props, "GuardrailIdentifier");
        if (identifier == null || identifier.isBlank()) {
            throw new AwsException("ValidationError", VERSION + " requires GuardrailIdentifier.", 400);
        }
        String description = ctx.resolveOptional(props, "Description");
        ObjectNode request = MAPPER.createObjectNode()
                .put("guardrailIdentifier", identifier.substring(identifier.lastIndexOf('/') + 1));
        if (description != null) {
            request.put("description", description);
        }
        access.require("bedrock:CreateGuardrailVersion", request, ctx.region());
        keyAccess.require("CreateGuardrailVersion", operationCaller.caller(ctx.region()),
                bedrock.getGuardrail(identifier, null, ctx.region()));
        Guardrail version = bedrock.createGuardrailVersion(identifier, description, ctx.region());
        r.setPhysicalId(version.getGuardrailId() + "|" + version.getVersion());
        r.getAttributes().put("GuardrailArn", version.getGuardrailArn());
        r.getAttributes().put("GuardrailId", version.getGuardrailId());
        r.getAttributes().put("Version", version.getVersion());
    }

    /** What CreateGuardrail and UpdateGuardrail take for the template's properties, without the tags. */
    private static ObjectNode request(JsonNode props, ProvisionContext ctx) {
        ObjectNode request = MAPPER.createObjectNode();
        put(request, "name", ctx.resolveOptional(props, "Name"));
        put(request, "description", ctx.resolveOptional(props, "Description"));
        put(request, "blockedInputMessaging", ctx.resolveOptional(props, "BlockedInputMessaging"));
        put(request, "blockedOutputsMessaging", ctx.resolveOptional(props, "BlockedOutputsMessaging"));
        put(request, "kmsKeyId", ctx.resolveOptional(props, "KmsKeyArn"));
        policy(request, props, "TopicPolicyConfig", ctx);
        policy(request, props, "ContentPolicyConfig", ctx);
        policy(request, props, "WordPolicyConfig", ctx);
        policy(request, props, "SensitiveInformationPolicyConfig", ctx);
        policy(request, props, "ContextualGroundingPolicyConfig", ctx);
        policy(request, props, "AutomatedReasoningPolicyConfig", ctx);
        policy(request, props, "CrossRegionConfig", ctx);
        return request;
    }

    private static void put(ObjectNode request, String member, String value) {
        if (value != null) {
            request.put(member, value);
        }
    }

    private static void policy(ObjectNode request, JsonNode props, String name, ProvisionContext ctx) {
        JsonNode value = ctx.engine().resolveNodeOmittingNoValue(props.path(name));
        if (value == null || value.isMissingNode() || value.isNull()) {
            return;
        }
        if (!value.isObject()) {
            throw new AwsException("ValidationError", name + " must be an object.", 400);
        }
        request.set(ApiShapeConverter.lowerFirst(name), typed(null, ApiShapeConverter.convert(value, API_NAMES)));
    }

    /**
     * The value with each scalar as the type Bedrock reads: a template may write a number or a flag as text, which a
     * parameter always is, and text as a number. What is no number or flag stays text, which Bedrock refuses.
     */
    private static JsonNode typed(String member, JsonNode value) {
        if (value.isObject()) {
            ObjectNode result = MAPPER.createObjectNode();
            value.properties().forEach(entry -> result.set(entry.getKey(), typed(entry.getKey(), entry.getValue())));
            return result;
        }
        if (value.isArray()) {
            ArrayNode result = MAPPER.createArrayNode();
            value.forEach(item -> result.add(typed(member, item)));
            return result;
        }
        String text = JsonNodes.asText(value);
        if (member != null && FLAGS.contains(member)
                && ("true".equalsIgnoreCase(text) || "false".equalsIgnoreCase(text))) {
            return MAPPER.getNodeFactory().booleanNode(Boolean.parseBoolean(text));
        }
        if (member != null && NUMBERS.contains(member)) {
            try {
                return MAPPER.getNodeFactory().numberNode(new BigDecimal(text));
            } catch (NumberFormatException e) {
                return MAPPER.getNodeFactory().stringNode(text);
            }
        }
        return MAPPER.getNodeFactory().stringNode(text);
    }

    private static ArrayNode tagList(Map<String, String> tags) {
        ArrayNode list = MAPPER.createArrayNode();
        tags.forEach((key, value) -> list.addObject().put("key", key).put("value", value));
        return list;
    }

    private void requireUpdate(String id, ObjectNode request, String region) {
        access.require("bedrock:UpdateGuardrail", request.deepCopy().put("guardrailIdentifier", id), region);
    }

    private void reconcileTags(String arn, Collection<String> managed, Map<String, String> desired, String region) {
        CfnRollback.reconcileTags(bedrock.listTags(arn, region), managed, desired, keys -> {
            ObjectNode request = MAPPER.createObjectNode().put("resourceARN", arn);
            keys.forEach(request.putArray("tagKeys")::add);
            access.require("bedrock:UntagResource", request, region);
            bedrock.untagResource(arn, keys, region);
        }, tags -> {
            ObjectNode request = MAPPER.createObjectNode().put("resourceARN", arn);
            request.set("tags", tagList(tags));
            access.require("bedrock:TagResource", request, region);
            bedrock.tagResource(arn, tags, region);
        });
    }

    private static void publish(StackResource r, Guardrail guardrail) {
        r.setPhysicalId(guardrail.getGuardrailArn());
        r.getAttributes().put("GuardrailArn", guardrail.getGuardrailArn());
        r.getAttributes().put("GuardrailId", guardrail.getGuardrailId());
        r.getAttributes().put("Version", guardrail.getVersion());
        r.getAttributes().put("Status", "READY");
        r.getAttributes().put("CreatedAt", guardrail.getCreatedAt().toString());
        r.getAttributes().put("UpdatedAt", guardrail.getUpdatedAt().toString());
    }

    /** A stub from before the types were provisioned made nothing, so there is nothing to delete. */
    @Override
    public void delete(StackResource resource, String region) {
        if (!CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        int separator = VERSION.equals(resourceType) ? physicalId.indexOf('|') : -1;
        String identifier = separator < 0 ? physicalId : physicalId.substring(0, separator);
        String version = separator < 0 ? null : physicalId.substring(separator + 1);
        CfnDeletes.safeDelete("guardrail", physicalId, () -> {
            ObjectNode request = MAPPER.createObjectNode().put("guardrailIdentifier",
                    bedrock.getGuardrail(identifier, version, region).getGuardrailId());
            if (version != null) {
                request.put("guardrailVersion", version);
            }
            access.require("bedrock:DeleteGuardrail", request, region);
            bedrock.deleteGuardrail(identifier, version, region);
        }, NOT_FOUND);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (!ReplacementCleanup.rollback(resource, this::delete)) {
            restore(resource);
        }
        return true;
    }

    private void restore(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return;
        }
        String region = CfnRollback.snapshotText(snapshot, "region");
        Guardrail earlier = MAPPER.treeToValue(snapshot.path("guardrail"), Guardrail.class);
        Guardrail restored = CfnRollback.takeTagsAlone(snapshot)
                ? bedrock.getGuardrail(earlier.getGuardrailId(), null, region) : restore(earlier, region);
        reconcileTags(restored.getGuardrailArn(), CfnRollback.snapshotTagKeys(snapshot),
                CfnRollback.snapshotTags(snapshot), region);
        String ownedTagKeys = CfnRollback.snapshotText(snapshot, "ownedTagKeys");
        if (ownedTagKeys == null) {
            resource.getAttributes().remove(TAG_KEYS_ATTR);
        } else {
            resource.getAttributes().put(TAG_KEYS_ATTR, ownedTagKeys);
        }
        publish(resource, restored);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
    }

    private Guardrail restore(Guardrail earlier, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        if (earlier.getCrossRegionDetails() != null) {
            request.putObject("crossRegionConfig").set("guardrailProfileIdentifier",
                    earlier.getCrossRegionDetails().path("guardrailProfileId"));
        }
        requireUpdate(earlier.getGuardrailId(), request, region);
        return bedrock.restoreGuardrail(earlier, region);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }
}
