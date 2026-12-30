package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * What the stack types of an EKS cluster's members share: a create undone when a later step of it fails, an update in
 * place with the snapshot that puts the member back, tags the stack owns apart from the ones added outside it, and
 * the wait for the cluster. {@code replacement-policy.tsv} gives these types to the engine, which records a
 * replacement once {@code provision} returns.
 */
abstract class EksMemberProvisioner implements CfnResourceProvisioner {

    static final String SNAPSHOT_ATTR = "__FlociEksMemberUpdateSnapshot";
    static final String TAG_KEYS_ATTR = "__FlociEksMemberTagKeys";
    static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    static final Runnable NOTHING = () -> { };
    private static final Set<ClusterStatus> CHANGING = EnumSet.of(ClusterStatus.CREATING, ClusterStatus.UPDATING);
    private static final Duration TIMEOUT = Duration.ofMinutes(15);
    private static final Duration POLL = Duration.ofMillis(200);

    /** The member an update starts from, null when there is none, and whether the update replaces it. */
    record Start(String priorId, boolean replaces) {

        /** Whether the update keeps the member it starts from. */
        boolean keeps() {
            return priorId != null && !replaces;
        }
    }

    abstract EksService eks();

    /** Puts back the settings {@code snapshot} holds; the tags are put back apart from them. */
    void restore(JsonNode snapshot) {
        // Nothing but the tags changes in place.
    }

    /** Puts back what the stack recorded of the member before the update {@code snapshot} is of. */
    void restoreRecords(StackResource r, JsonNode snapshot) {
        Ec2Tags.restoreRecord(r, TAG_KEYS_ATTR, snapshot);
    }

    /** Begins a provision. A stack from before the type had a provisioner holds a stub, which names no member. */
    static Start start(StackResource r, ProvisionContext ctx, PropertyChanges changes) {
        r.getAttributes().remove(SNAPSHOT_ATTR);
        if (!ctx.isUpdate()) {
            return new Start(null, false);
        }
        ReplacementCleanup.endRollbackRetry(r);
        return CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes()) ? new Start(null, false)
                : new Start(ctx.priorPhysicalId(), changes.requiresReplacement());
    }

    /**
     * The cluster {@code name} once it is not coming up any more. One the stack only names may still start, and takes
     * no member before it is active; one that ends in another state is returned as it is, for the service to refuse.
     */
    Cluster settledCluster(String name) {
        return settled("cluster " + name, eks().describeCluster(name), () -> eks().describeCluster(name),
                cluster -> CHANGING.contains(cluster.getStatus()));
    }

    /**
     * Deletes the member {@code physicalId} names, {@code cluster|name}. Nothing is asked of a cluster that is gone,
     * being deleted or failed: it takes no request for its members, and they end with it.
     */
    void remove(String label, String physicalId, BiConsumer<Cluster, String> deletion) {
        String[] names = physicalId == null ? new String[0] : physicalId.split("\\|", -1);
        if (names.length == 2) {
            found(() -> settledCluster(names[0])).filter(cluster -> cluster.getStatus() == ClusterStatus.ACTIVE)
                    .ifPresent(cluster -> CfnDeletes.safeDelete(label, physicalId,
                            () -> deletion.accept(cluster, names[1]), "ResourceNotFoundException"));
        }
    }

    /** What {@code read} answers, or empty when EKS has no such resource. */
    static <T> Optional<T> found(Supplier<T> read) {
        return Optional.ofNullable(EksCfnProvisioner.orNullWhenGone(read));
    }

    /**
     * Waits until {@code made}, a resource of {@code type} that EKS answered a create with, is ACTIVE, which is when
     * CloudFormation reports it complete. One that ends in another status fails with the issues its health gives.
     */
    <T> void awaitActive(String type, String id, T made, Supplier<T> read, Function<T, Object> status,
                         Function<T, Object> health) {
        T done = settled(type.substring(type.lastIndexOf(':') + 1) + " " + id, made, read,
                state -> "CREATING".equals(String.valueOf(status.apply(state))));
        String reached = String.valueOf(status.apply(done));
        if (!"ACTIVE".equals(reached)) {
            throw new AwsException("NotStabilized", "Resource of type '" + type + "' with identifier '" + id
                    + "' did not stabilize: it is " + reached + "." + issues(health.apply(done)), 400);
        }
    }

    /** The issues of a resource's health; empty when it gives none. */
    private static String issues(Object health) {
        List<String> issues = MAPPER.valueToTree(health).path("issues").valueStream()
                .map(issue -> "Issue(Code=" + text(issue, "code") + ", Message=" + text(issue, "message")
                        + ", ResourceIds=" + texts(issue, "resourceIds") + ")").toList();
        return issues.isEmpty() ? "" : " " + issues;
    }

    /** {@code first}, or what {@code read} answers for {@code what} once {@code changing} no longer holds of it. */
    private <T> T settled(String what, T first, Supplier<T> read, Predicate<T> changing) {
        T state = first;
        for (Duration waited = Duration.ZERO; changing.test(state); waited = waited.plus(POLL)) {
            if (waited.compareTo(TIMEOUT) >= 0) {
                throw new AwsException("NotStabilized", "The EKS " + what + " did not become ready in "
                        + TIMEOUT.toMinutes() + " minutes.", 400);
            }
            try {
                Thread.sleep(POLL);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for the EKS " + what, e);
            }
            state = read.get();
        }
        return state;
    }

    /**
     * Makes the member, whose physical id {@code create} returns, then runs {@code rest}, and deletes the member again
     * when that fails.
     */
    void create(StackResource r, ProvisionContext ctx, Start start, Supplier<String> create, Runnable rest) {
        try {
            r.setPhysicalId(create.get());
            CfnRollback.guarded(r, ctx, true,
                    () -> delete(r.getResourceType(), r.getPhysicalId(), ctx.region()), NOTHING, rest);
        } catch (RuntimeException failure) {
            if (start.replaces() && !r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR)) {
                // No replacement was left behind, so the member the update started from is untouched.
                r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
            }
            throw failure;
        }
        if (start.keeps()) {
            // The member the update started from is gone, so this one is the update's to undo.
            CfnRollback.recordCreatedByUpdate(r, ctx, SNAPSHOT_ATTR);
        }
    }

    /**
     * Changes the member {@code arn} in place: {@code settings}, whose prior values {@code snapshot} holds, then its
     * tags. A failure here, or a later resource's, puts both back.
     */
    void update(StackResource r, ProvisionContext ctx, String arn, ObjectNode snapshot, Map<String, String> tags,
                Runnable settings) {
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Map<String, String> current = new HashMap<>(eks().listTagsForResource(arn));
        snapshot.put("arn", arn);
        Ec2Tags.snapshotOwned(snapshot, owned, tags, current, r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, NOTHING, () -> undo(snapshot), () -> {
            settings.run();
            retag(arn, Ec2Tags.touched(owned, tags), tags, current);
        });
    }

    private void undo(JsonNode snapshot) {
        restore(snapshot);
        String arn = CfnRollback.snapshotText(snapshot, "arn");
        retag(arn, Ec2Tags.touchedKeys(snapshot), CfnRollback.snapshotTags(snapshot),
                eks().listTagsForResource(arn));
    }

    /** Writes only what differs. */
    private void retag(String arn, Collection<String> managed, Map<String, String> desired,
                       Map<String, String> current) {
        Map<String, String> written = new HashMap<>(desired);
        written.entrySet().removeIf(tag -> Objects.equals(tag.getValue(), current.get(tag.getKey())));
        List<String> dropped = managed.stream()
                .filter(key -> !desired.containsKey(key) && current.containsKey(key)).toList();
        CfnRollback.reconcileTags(dropped, written, keys -> eks().untagResource(arn, keys),
                tags -> eks().tagResource(arn, tags));
    }

    /** The text of the resolved property {@code name}; null when the template leaves it out. */
    static String text(JsonNode properties, String name) {
        return JsonNodes.asText(properties.path(name), null);
    }

    /** The strings of the resolved list property {@code name}; null when the template leaves it out. */
    static List<String> texts(JsonNode properties, String name) {
        JsonNode list = properties.path(name);
        return list.isArray() ? list.valueStream().map(JsonNodes::asText).toList() : null;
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
     * A replacement is undone through the cleanup record, an update in place from its snapshot, which a failed restore
     * keeps for ContinueUpdateRollback. A member the update made because the prior one was gone is deleted.
     */
    boolean undoUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            resource.getAttributes().remove(SNAPSHOT_ATTR);
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        if (CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT_ATTR, null,
                (id, region) -> delete(resource.getResourceType(), id, region))) {
            return true;
        }
        undo(snapshot);
        restoreRecords(resource, snapshot);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }
}
