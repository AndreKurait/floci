package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * What the types share whose updates change the resource where it is: an update keeps the settings and the tags it found,
 * and a rollback puts them back.
 */
abstract class InPlaceCfnLifecycle implements CfnResourceProvisioner {

    static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    static final String SNAPSHOT_ATTR = "__FlociDefinitionUpdateSnapshot";
    /** Beside a snapshot of what {@link #takeOver} found, not of what an update of the stack's own resource did. */
    private static final String TAKEN_OVER_ATTR = "__FlociDefinitionTakenOver";
    static final String TAG_KEYS_ATTR = "__FlociDefinitionTagKeys";

    /** As {@link #left}, for what writes every property: a create and a rollback. */
    static final Predicate<String> NOTHING_LEFT = property -> false;

    abstract Map<String, String> heldTags(String arn, String region);

    abstract void tag(String arn, Map<String, String> tags, String region);

    abstract void untag(String arn, List<String> keys, String region);

    /** The definition {@code physicalId} names, in the form {@link #restore} takes. */
    abstract Object held(String resourceType, String physicalId, String region);

    /** As {@link #held}, for a type whose physical ID alone does not tell which one {@code owner} is. */
    Object heldOf(StackResource owner, String region) {
        return held(owner.getResourceType(), owner.getPhysicalId(), region);
    }

    /** Puts back {@code held}, a definition {@link #held} gave before an update. */
    abstract void restore(String resourceType, String physicalId, JsonNode held, String region);

    /**
     * Fails as {@link #held} does where the resource was deleted since. CloudFormation makes none again to roll back
     * (docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/using-cfn-updating-stacks-continueupdaterollback.html),
     * and who may only update it was not asked for more.
     */
    void requireHeld(String resourceType, String physicalId, String region) {
        release(MAPPER.valueToTree(held(resourceType, physicalId, region)));
    }

    /** As {@link #restore} after an update of the tags alone, for a type whose tags are part of the definition. */
    void restoreTags(String resourceType, String physicalId, JsonNode held, String region) {
        restore(resourceType, physicalId, held, region);
    }

    /** Lets go of what {@link #held} kept apart from {@code held}, a definition whose snapshot is dropped. */
    void release(JsonNode held) {
    }

    /** As {@code delete}, of what {@code owner} made or displaced, for a type that keeps on it what that needs. */
    void deleteOwned(StackResource owner, String resourceType, String physicalId, String region) {
        delete(resourceType, physicalId, region);
    }

    /** What deletes an entity {@code owner} displaced or made in an update that failed. */
    ReplacementCleanup.Deleter deleter(StackResource owner) {
        return (resourceType, physicalId, region) -> deleteOwned(owner, resourceType, physicalId, region);
    }

    /** Ends what an earlier update left on the resource; true for a stub, which a stack made before it had the type. */
    boolean begin(StackResource r, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        dropSnapshot(r);
        return CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
    }

    private void dropSnapshot(StackResource r) {
        r.getAttributes().remove(TAKEN_OVER_ATTR);
        String recorded = r.getAttributes().remove(SNAPSHOT_ATTR);
        if (recorded == null) {
            return;
        }
        try {
            release(MAPPER.readTree(recorded).path("held"));
        } catch (JacksonException ignored) {
            // a snapshot that cannot be read names nothing that was kept apart
        }
    }

    /** Which properties the provision leaves as the resource has them, so that their actions are not run. */
    static Predicate<String> left(StackResource r, JsonNode props, boolean creates, ProvisionContext ctx) {
        return creates ? NOTHING_LEFT : property -> ctx.leaves(r.getResourceType(), props, property);
    }

    /** Gives {@code wanted} what {@code held} has for the member {@code name}, or none. */
    static void keep(ObjectNode wanted, String name, JsonNode held) {
        if (held.hasNonNull(name)) {
            wanted.set(name, held.get(name));
        } else {
            wanted.remove(name);
        }
    }

    /** The template's properties with the types their schema gives them. */
    static JsonNode values(StackResource r, JsonNode props, ProvisionContext ctx) {
        return CfnPropertyTypes.readValidated(r.getResourceType(), props, ctx.engine());
    }

    /** A request with the members of {@code values} named, where it has them. */
    static ObjectNode take(JsonNode values, String... names) {
        ObjectNode request = MAPPER.createObjectNode();
        for (String name : names) {
            if (values.hasNonNull(name)) {
                request.set(name, values.get(name));
            }
        }
        return request;
    }

    /** The structure {@code name} of {@code values}, empty when it has none. */
    static ObjectNode structure(JsonNode values, String name) {
        return values.path(name) instanceof ObjectNode structure ? structure.deepCopy() : MAPPER.createObjectNode();
    }

    /** Gives the member {@code from} the name {@code to}, which the API has for it. */
    static void rename(ObjectNode structure, String from, String to) {
        JsonNode value = structure.remove(from);
        if (value != null) {
            structure.set(to, value);
        }
    }

    static String text(JsonNode values, String name) {
        return JsonNodes.asText(values.path(name), null);
    }

    /** The list of texts {@code name} of {@code values}, null when it has none. */
    static List<String> texts(JsonNode values, String name) {
        return values.hasNonNull(name) ? values.get(name).valueStream().map(JsonNodes::asText).toList() : null;
    }

    static Boolean flag(JsonNode values, String name) {
        return values.hasNonNull(name) ? values.get(name).asBoolean() : null;
    }

    static Integer number(JsonNode values, String name) {
        return values.hasNonNull(name) ? values.get(name).asInt() : null;
    }

    /** Runs {@code create}; its error {@code taken}, for a name in use, becomes the one of every CloudFormation type. */
    static void create(String resourceType, String name, String taken, Runnable create) {
        try {
            create.run();
        } catch (AwsException refused) {
            if (taken.equals(refused.getErrorCode())) {
                throw CfnExceptions.alreadyExists(resourceType, name);
            }
            throw refused;
        }
    }

    /**
     * Runs {@code write}, which changes the resource where it is, and gives it {@code tags}. A failure puts back the
     * definition and the tags it had. A null {@code arn} is for a type without tags. An update that leaves the tags
     * does not write them, and one that changes nothing else does not run {@code write}: the caller was asked for
     * neither, so what was changed outside the stack stays, also where the update is undone.
     */
    void change(StackResource r, String arn, Map<String, String> tags, ProvisionContext ctx, Runnable write) {
        String region = ctx.region();
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot(r, arn, tags, owned, ctx).toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undo(r), () -> {
            if (arn == null || !ctx.changesTagsAlone(r)) {
                write.run();
            }
            if (arn != null && !ctx.leavesTags(r)) {
                retag(arn, region, MovedTags.dropped(owned, tags), ctx.givenTags(r, tags));
            }
        }, () -> unchanged(r, arn, tags, owned, ctx));
    }

    /**
     * As {@link #change}, where {@code write} makes the resource again, as it was deleted outside the stack: the
     * rollback deletes it, and asks for that.
     */
    void makeAgain(StackResource r, ProvisionContext ctx, Runnable write) {
        change(r, null, Map.of(), ctx, () -> {
            write.run();
            ctx.undoneByDelete(r);
        });
    }

    /** Whether the resource still is what the snapshot holds, so there is nothing to undo: that ends the snapshot. */
    private boolean unchanged(StackResource r, String arn, Map<String, String> tags, Set<String> owned,
                              ProvisionContext ctx) {
        ObjectNode now = snapshot(r, arn, tags, owned, ctx);
        release(now.path("held"));
        if (!now.toString().equals(r.getAttributes().get(SNAPSHOT_ATTR))) {
            return false;
        }
        dropSnapshot(r);
        return true;
    }

    private ObjectNode snapshot(StackResource r, String arn, Map<String, String> tags, Set<String> owned,
                                ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region);
        snapshot.set("held", MAPPER.valueToTree(heldOf(r, region)));
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        if (arn != null) {
            snapshot.put("arn", arn);
            CfnRollback.putTagSnapshot(snapshot, r, ctx, Ec2Tags.touched(owned, tags), heldTags(arn, region));
            owned.forEach(snapshot.putArray("ownedTagKeys")::add);
        }
        return snapshot;
    }

    /** Adds {@code value} to what {@link #restore} is given, for a {@link #change} whose own steps it needs to know. */
    static void rememberForUndo(StackResource r, String name, JsonNode value) {
        JsonNode snapshot = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (snapshot != null && snapshot.path("held") instanceof ObjectNode held) {
            held.set(name, value);
            r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        }
    }

    /**
     * As {@link #change}, for a create that finds the resource there: the stack has given it none of its tags yet. One
     * that fails and is undone made nothing, so there is no resource for the rollback to delete.
     */
    void takeOver(StackResource r, String arn, Map<String, String> tags, ProvisionContext ctx, Runnable write) {
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, Map.of());
        r.getAttributes().put(TAKEN_OVER_ATTR, "true");
        try {
            change(r, arn, tags, ctx, write);
        } catch (RuntimeException e) {
            if (!changedInPlace(r)) {
                r.setPhysicalId(ctx.priorPhysicalId());
            }
            throw e;
        }
    }

    /** Whether the resource was there before the provision, which left what {@link #undo} puts back. */
    static boolean changedInPlace(StackResource resource) {
        return resource.getAttributes().containsKey(SNAPSHOT_ATTR);
    }

    @Override
    public boolean undoTakeover(StackResource resource, String region) {
        boolean tookOver = changedInPlace(resource);
        undo(resource);
        return tookOver;
    }

    @Override
    public String takeoverRecord() {
        return SNAPSHOT_ATTR;
    }

    /**
     * A provisioner of this kind gives the resource a new physical ID only once it has created what that names, or
     * right before {@link #takeOver}, which leaves a snapshot or the old ID.
     */
    @Override
    public void undoFailedCreate(StackResource r, ProvisionContext ctx, RuntimeException failure) {
        boolean created = r.getPhysicalId() != null && !r.getPhysicalId().equals(ctx.priorPhysicalId())
                && !changedInPlace(r);
        if (created) {
            CfnRollback.guarded(r, ctx, true, () -> delete(r, ctx.region()), () -> { }, () -> {
                throw failure;
            });
        }
    }

    /** Records what the resource now has, for the next update to compare. */
    static void settle(StackResource r, Map<String, String> tags, String digest) {
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        SettledValues.record(r, digest);
    }

    /**
     * Puts back what the update found, for a failure of the update itself as for a rollback. After an update of the
     * tags alone, whoever undoes it is asked for the tags alone, so the definition stays as it is by then. That undo
     * fails as well where the resource was deleted since: its service may take tags for an ARN that names nothing.
     */
    void undo(StackResource r) {
        JsonNode snapshot = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return;
        }
        String region = CfnRollback.snapshotText(snapshot, "region");
        String arn = CfnRollback.snapshotText(snapshot, "arn");
        if (!CfnRollback.takeTagsAlone(snapshot)) {
            restore(r.getResourceType(), r.getPhysicalId(), snapshot.path("held"), region);
        } else if (arn == null) {
            restoreTags(r.getResourceType(), r.getPhysicalId(), snapshot.path("held"), region);
        } else {
            release(MAPPER.valueToTree(heldOf(r, region)));
        }
        if (arn != null) {
            retag(arn, region, CfnRollback.snapshotTagKeys(snapshot), CfnRollback.snapshotTags(snapshot));
            r.getAttributes().put(TAG_KEYS_ATTR, snapshot.path("ownedTagKeys").toString());
        }
        dropSnapshot(r);
    }

    private void retag(String arn, String region, Collection<String> managed, Map<String, String> tags) {
        CfnRollback.reconcileTags(heldTags(arn, region), managed, tags,
                keys -> untag(arn, keys, region), changed -> tag(arn, changed, region));
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, SNAPSHOT_ATTR, snapshot -> snapshot.set("held",
                MAPPER.valueToTree(heldOf(resource, CfnRollback.snapshotText(snapshot, "region")))));
    }

    /** What a provisioner's {@code rollbackUpdate} does: undoes a replacement, or puts back what an update found. */
    boolean undoUpdate(StackResource resource) {
        SettledValues.forget(resource);
        // First what a replacement took over, which is not deleted after that.
        undo(resource);
        ReplacementCleanup.rollback(resource, deleter(resource));
        return true;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        SettledValues.carryFailedUndo(previous, attempted, SNAPSHOT_ATTR);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return completeUpdate(resource, displacedDeleter(resource));
    }

    UpdateCleanupResult completeUpdate(StackResource resource, ReplacementCleanup.Deleter displaced) {
        dropSnapshot(resource);
        return ReplacementCleanup.complete(resource, displaced);
    }

    @Override
    public UpdateCleanupResult completeDeleteCleanup(StackResource resource) {
        return completeDeleteCleanup(resource, displacedDeleter(resource));
    }

    /** The delete that follows can be the rollback of the create, which puts back what that took over. */
    UpdateCleanupResult completeDeleteCleanup(StackResource resource, ReplacementCleanup.Deleter displaced) {
        return resource.getAttributes().containsKey(TAKEN_OVER_ATTR)
                ? ReplacementCleanup.complete(resource, displaced) : completeUpdate(resource, displaced);
    }

    /**
     * What deletes an entity a committed update displaced: a type that takes a snapshot of it first, under
     * {@code UpdateReplacePolicy: Snapshot}, answers one that deletes only once the snapshot exists.
     */
    ReplacementCleanup.Deleter displacedDeleter(StackResource resource) {
        return deleter(resource);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        dropSnapshot(resource);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public void clearDeleteCleanup(StackResource resource) {
        if (resource.getAttributes().containsKey(TAKEN_OVER_ATTR)) {
            ReplacementCleanup.clear(resource);
        } else {
            clearUpdate(resource);
        }
    }
}
