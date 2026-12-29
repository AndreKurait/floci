package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the RDS types with a provisioner of their own share: the engine records their replacement, an update changes
 * only the tags the stack owns, and an in-place update is undone from the snapshot taken before it.
 */
abstract class RdsCfnLifecycle implements CfnResourceProvisioner {

    static final String SNAPSHOT_ATTR = "__FlociRdsUpdateSnapshot";
    static final String TAG_KEYS_ATTR = "__FlociRdsTagKeys";
    /** The ARN, in the snapshot of an update that changed the tags alone, whose undo leaves the settings, too. */
    private static final String TAGGED_ALONE = "taggedAlone";
    static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    abstract RdsService rds();

    abstract String type();

    /** Puts what {@link #restoreSettings} needs into {@code snapshot}: the settings the resource has now. */
    abstract void recordSettings(String name, String region, ObjectNode snapshot);

    /** Puts back what {@link #recordSettings} recorded, the tags aside, and answers the resource's ARN. */
    abstract String restoreSettings(String name, String region, JsonNode snapshot);

    @Override
    public Set<String> resourceTypes() {
        return Set.of(type());
    }

    static void begin(StackResource r, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
    }

    /** Whether a stack from before the type had a provisioner holds the dispatcher's stub, which names no resource. */
    static boolean isStub(StackResource r, ProvisionContext ctx) {
        return ctx.isUpdate() && CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
    }

    static String required(ProvisionContext ctx, JsonNode props, String name) {
        String value = ctx.resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            throw CfnPropertyTypes.modelValidation("#: required key [" + name + "] not found)");
        }
        return value;
    }

    /** Runs {@code create}. When it fails, the resource a replacing update started from is untouched. */
    static void create(StackResource r, ProvisionContext ctx, boolean stub, Runnable create) {
        try {
            create.run();
        } catch (RuntimeException failure) {
            if (ctx.isUpdate() && !stub) {
                r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
            }
            throw failure;
        }
    }

    /**
     * Runs {@code change} and moves the stack's tags, after
     * {@link #recordSettings}. A failure puts both back. As in {@link InPlaceCfnLifecycle#change}, an update
     * that leaves the tags does not write them, and one that changes nothing else does not run {@code change}.
     */
    void updateInPlace(StackResource r, ProvisionContext ctx, String name, String arn, Map<String, String> current,
                       Map<String, String> tags, Runnable change) {
        updateInPlace(r, ctx, name, arn, current, tags, Set.of(), change);
    }

    /** {@code unsent} names the recorded settings that {@code change} leaves, so that its undo leaves them too. */
    void updateInPlace(StackResource r, ProvisionContext ctx, String name, String arn, Map<String, String> current,
                       Map<String, String> tags, Set<String> unsent, Runnable change) {
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", ctx.region());
        snapshot.put("name", name);
        recordSettings(name, ctx.region(), snapshot);
        snapshot.remove(unsent);
        boolean tagsAlone = ctx.changesTagsAlone(r);
        if (tagsAlone) {
            snapshot.put(TAGGED_ALONE, arn);
        }
        Ec2Tags.snapshotOwned(snapshot, owned, tags, current, r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restore(snapshot), () -> {
            if (!tagsAlone) {
                change.run();
            }
            if (!ctx.leavesTags(r)) {
                retag(arn, MovedTags.dropped(owned, tags), ctx.givenTags(r, tags));
            }
        });
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, SNAPSHOT_ATTR, before -> {
            List<String> recorded = List.copyOf(before.propertyNames());
            recordSettings(CfnRollback.snapshotText(before, "name"), CfnRollback.snapshotText(before, "region"), before);
            return before.retain(recorded);
        });
    }

    private void restore(JsonNode snapshot) {
        String tagged = CfnRollback.snapshotText(snapshot, TAGGED_ALONE);
        String arn = tagged != null ? tagged : restoreSettings(JsonNodes.asText(snapshot.path("name")),
                JsonNodes.asText(snapshot.path("region")), snapshot);
        Map<String, String> tags = CfnRollback.snapshotTags(snapshot);
        retag(arn, MovedTags.dropped(texts(snapshot.path("touched")), tags), tags);
    }

    private void retag(String arn, Set<String> dropped, Map<String, String> given) {
        if (!dropped.isEmpty() || !given.isEmpty()) {
            rds().replaceTags(arn, given, List.copyOf(dropped));
        }
    }

    static List<String> texts(JsonNode values) {
        List<String> texts = new ArrayList<>();
        values.forEach(value -> texts.add(JsonNodes.asText(value)));
        return texts;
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
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /** Keeps the snapshot of an in-place undo that failed, for ContinueUpdateRollback to retry. */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
    }

    /**
     * A replacement is undone through the cleanup record, an in-place update from the snapshot taken before it, which
     * survives a failed restore for ContinueUpdateRollback to retry.
     */
    boolean undoUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        restore(snapshot);
        Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, snapshot);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }
}
