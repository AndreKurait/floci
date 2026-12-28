package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Provisions {@code AWS::KMS::ReplicaKey}, the replica of a multi-Region key in the stack's Region. */
@ApplicationScoped
public class KmsReplicaKeyCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::KMS::ReplicaKey";
    private static final String SNAPSHOT_ATTR = "__FlociKmsReplicaKeyUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociKmsReplicaKeyTagKeys";
    static final String PENDING_WINDOW_ATTR = "__FlociKmsReplicaKeyPendingWindow";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final KmsService kms;
    private final CfnResourceAccess access;

    @Inject
    public KmsReplicaKeyCfnProvisioner(KmsService kms, CfnResourceAccess access) {
        this.kms = kms;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean update = ctx.isUpdate() && !ctx.changes(TYPE, props).requiresReplacement()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        String digest = SettledValues.digest(props, ctx);
        if (update && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        String policy = props == null ? null : ctx.engine().resolveJsonAttributeStrict(props.path("KeyPolicy"));
        if (policy == null || policy.isBlank()) {
            throw new AwsException("ValidationError", "Property KeyPolicy is required.", 400);
        }
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        ReservedTags.rejectReservedTagsOnUpdate(tags);
        String description = ctx.resolveOptional(props, "Description");
        Boolean enabled = ctx.resolveOptionalBoolean(props, "Enabled");
        Integer pendingWindow = ctx.resolveOptionalInt(props, "PendingWindowInDays");
        if (pendingWindow != null) {
            KmsService.pendingWindowInDays(pendingWindow);
        }
        if (update) {
            update(r, props, description, policy, enabled, tags, ctx);
        } else {
            create(r, ctx.resolveOptional(props, "PrimaryKeyArn"), description, policy, enabled, tags, ctx);
        }
        if (pendingWindow == null) {
            r.getAttributes().remove(PENDING_WINDOW_ATTR);
        } else {
            r.getAttributes().put(PENDING_WINDOW_ATTR, pendingWindow.toString());
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        SettledValues.record(r, digest);
    }

    /**
     * {@code ReplicateKey} is a request to the primary key's Region, checked with the primary key's policy there. The
     * replica it makes needs {@code kms:CreateKey}, and {@code kms:TagResource} for its tags, in the stack's Region:
     * https://docs.aws.amazon.com/kms/latest/APIReference/API_ReplicateKey.html
     */
    private void create(StackResource r, String primary, String description, String policy, Boolean enabled,
                        Map<String, String> tags, ProvisionContext ctx) {
        KmsService.refuseAliases("ReplicateKey", member -> "KeyId".equals(member) ? primary : null);
        if (!AwsArnUtils.isArnFor(primary, "kms")) {
            throw new AwsException("ValidationError", "PrimaryKeyArn must be the ARN of a KMS key.", 400);
        }
        String primaryRegion = AwsArnUtils.parse(primary).region();
        String region = ctx.region();
        ObjectNode request = MAPPER.createObjectNode().put("KeyId", primary).put("ReplicaRegion", region)
                .put("Description", description).put("Policy", policy);
        ArrayNode requested = request.putArray("Tags");
        tags.forEach((key, value) -> requested.addObject().put("TagKey", key).put("TagValue", value));
        access.requireAction("kms:ReplicateKey", "kms:ReplicateKey", request, primaryRegion);
        if (access.enforces()) {
            KmsKey source = kms.describeKey(primary, primaryRegion);
            ObjectNode made = request.deepCopy().put("MultiRegion", true).put("Origin", source.getOrigin())
                    .put("KeySpec", Objects.toString(source.getKeySpec(), null))
                    .put("KeyUsage", Objects.toString(source.getKeyUsage(), null));
            made.remove(List.of("KeyId", "ReplicaRegion"));
            access.require("kms:CreateKey", made, region);
        }
        KmsKey replica = kms.replicateKey(primary, description, policy, tags, region, primaryRegion,
                KmsCfnProvisioner.operationCaller(kms, ctx));
        String id = replica.getKeyId();
        r.setPhysicalId(id);
        r.getAttributes().put("Arn", replica.getArn());
        r.getAttributes().put("KeyId", id);
        CfnRollback.guarded(r, ctx, true, () -> delete(TYPE, id, region), () -> { }, () -> {
            if (Boolean.FALSE.equals(enabled) && replica.isEnabled()) {
                KmsCfnProvisioner.requireDisable(r, ctx, id);
                kms.disableKey(id, region);
            }
        });
    }

    /**
     * What the template declares, or declared until now, goes to the replica: a dropped description is empty and a
     * dropped {@code Enabled} is true. A setting the stack never had, or that this update leaves, keeps the value set
     * outside it: each has an action of its own, which is required for the ones that change only.
     */
    private void update(StackResource r, JsonNode props, String description, String policy, Boolean enabled,
                        Map<String, String> tags, ProvisionContext ctx) {
        String region = ctx.region();
        String id = ctx.priorPhysicalId();
        KmsKey held = kms.describeKey(id, region);
        if ("PendingDeletion".equals(held.getKeyState())) {
            throw new AwsException("NotFound", "Resource of type '" + TYPE + "' with identifier '" + id
                    + "' was not found.", 404);
        }
        ObjectNode wanted = MAPPER.createObjectNode();
        if (!ctx.leaves(TYPE, props, "KeyPolicy")) {
            wanted.put("policy", policy);
        }
        if (!ctx.leaves(TYPE, props, "Description")) {
            wanted.put("description", description == null && ctx.previouslyDeclared("Description") ? "" : description);
        }
        if (!ctx.leaves(TYPE, props, "Enabled")) {
            // A replica that waits for its key material can't be enabled.
            wanted.put("enabled", enabled == null && ctx.previouslyDeclared("Enabled")
                    && !"PendingImport".equals(held.getKeyState()) ? Boolean.TRUE : enabled);
        }
        if (wanted.has("policy") && !policy.equals(held.getPolicy())) {
            access.require("kms:PutKeyPolicy", MAPPER.createObjectNode().put("KeyId", id).put("Policy", policy), region);
        }
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region)
                .put("pendingWindow", r.getAttributes().get(PENDING_WINDOW_ATTR));
        snapshot.set("before", settings(held));
        CfnRollback.putTagSnapshot(snapshot, r, ctx, Ec2Tags.touched(owned, tags), held.getTags());
        owned.forEach(snapshot.putArray("ownedTagKeys")::add);
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        KmsService.GrantCaller caller = KmsCfnProvisioner.operationCaller(kms, ctx);
        boolean leavesTags = ctx.leaves(TYPE, props, "Tags");
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undo(r),
                () -> settle(id, wanted, leavesTags ? Set.of() : MovedTags.dropped(owned, tags),
                        leavesTags ? Map.of() : ctx.givenTags(r, tags), region, caller));
    }

    private void undo(StackResource r) {
        JsonNode snapshot = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return;
        }
        String region = CfnRollback.snapshotText(snapshot, "region");
        String id = r.getPhysicalId();
        JsonNode wanted = CfnRollback.takeTagsAlone(snapshot) ? MAPPER.createObjectNode() : snapshot.path("before");
        settle(id, wanted, CfnRollback.snapshotTagKeys(snapshot), CfnRollback.snapshotTags(snapshot), region, null);
        String window = CfnRollback.snapshotText(snapshot, "pendingWindow");
        if (window == null) {
            r.getAttributes().remove(PENDING_WINDOW_ATTR);
        } else {
            r.getAttributes().put(PENDING_WINDOW_ATTR, window);
        }
        r.getAttributes().put(TAG_KEYS_ATTR, snapshot.path("ownedTagKeys").toString());
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    /**
     * Writes what differs, leaving a setting that is null as it is. The key is disabled before and enabled after its
     * policy and tags change, so that it serves nobody whom only the earlier or only the later ones let in. A
     * {@code caller} makes a policy that would lock it out refused; an undo, which puts back what the key had, passes
     * none.
     */
    private void settle(String id, JsonNode wanted, Collection<String> managedTags, Map<String, String> tags,
                        String region, KmsService.GrantCaller caller) {
        KmsKey held = kms.describeKey(id, region);
        boolean enabledNow = held.isEnabled();
        boolean enabled = JsonNodes.asBoolean(wanted.path("enabled"), enabledNow);
        String description = CfnRollback.snapshotText(wanted, "description");
        boolean describes = description != null
                && !description.equals(Objects.requireNonNullElse(held.getDescription(), ""));
        String policy = CfnRollback.snapshotText(wanted, "policy");
        boolean changesPolicy = policy != null && !policy.equals(held.getPolicy());
        if (enabledNow && !enabled) {
            kms.disableKey(id, region);
        }
        if (describes) {
            kms.updateKeyDescription(id, description, region);
        }
        if (changesPolicy) {
            kms.putKeyPolicy(id, policy, region, caller);
        }
        CfnRollback.reconcileTags(Map.copyOf(held.getTags()), managedTags, tags,
                keys -> kms.untagResource(id, keys, region), changed -> kms.tagResource(id, changed, region));
        if (enabled && !enabledNow) {
            kms.enableKey(id, region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        schedule(physicalId, KmsService.pendingWindowInDays(null), region);
    }

    @Override
    public void delete(StackResource resource, String region) {
        String window = resource.getAttributes().get(PENDING_WINDOW_ATTR);
        schedule(resource.getPhysicalId(), KmsService.pendingWindowInDays(window == null ? null
                : Integer.valueOf(window)), region);
    }

    private void schedule(String id, int days, String region) {
        CfnDeletes.safeDelete("KMS replica key", id, () -> kms.scheduleKeyDeletion(id, days, region),
                "NotFoundException", "KMSInvalidStateException");
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, SNAPSHOT_ATTR, before -> before.set("before", settings(
                kms.describeKey(resource.getPhysicalId(), CfnRollback.snapshotText(before, "region")))));
    }

    private static ObjectNode settings(KmsKey held) {
        return MAPPER.createObjectNode().put("policy", held.getPolicy()).put("enabled", held.isEnabled())
                .put("description", Objects.requireNonNullElse(held.getDescription(), ""));
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        SettledValues.forget(resource);
        if (!ReplacementCleanup.rollback(resource, this::delete)) {
            undo(resource);
        }
        return true;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        SettledValues.carryFailedUndo(previous, attempted, SNAPSHOT_ATTR);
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
