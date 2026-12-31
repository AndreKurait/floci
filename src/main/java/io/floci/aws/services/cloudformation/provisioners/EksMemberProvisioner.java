package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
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
import java.time.Instant;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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
    private static final Set<ClusterStatus> CHANGING = EnumSet.of(ClusterStatus.CREATING, ClusterStatus.UPDATING);
    private static final Duration TIMEOUT = Duration.ofMinutes(15);
    private static final int MAX_GENERATED_NAME = 63;
    static final Runnable NOTHING = () -> { };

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

    void tag(String arn, Map<String, String> tags, String region) {
        eks().tagResource(arn, tags);
    }

    void untag(String arn, List<String> keys, String region) {
        eks().untagResource(arn, keys);
    }

    /** Puts back what the stack recorded of the member before the update {@code snapshot} is of. */
    void restoreRecords(StackResource r, JsonNode snapshot) {
        Ec2Tags.restoreRecord(r, TAG_KEYS_ATTR, snapshot);
    }

    /** By {@link #undoUpdate}. Each type says so itself, as {@code rollback-policy.tsv} calls the rollback its own. */
    @Override
    public abstract boolean rollbackUpdate(StackResource resource);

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
        return settled("cluster " + name, () -> eks().describeCluster(name),
                cluster -> CHANGING.contains(cluster.getStatus()));
    }

    /**
     * The cluster {@code name} to delete a member from. Empty for a cluster that is gone, being deleted or failed: it
     * takes no request for its members, and they end with it.
     */
    Optional<Cluster> activeCluster(String name) {
        return found(() -> settledCluster(name)).filter(cluster -> cluster.getStatus() == ClusterStatus.ACTIVE);
    }

    /** What {@code read} answers, or empty when EKS has no such resource. */
    static <T> Optional<T> found(Supplier<T> read) {
        try {
            return Optional.of(read.get());
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return Optional.empty();
            }
            throw e;
        }
    }

    /**
     * {@code made}, a resource of {@code type} that EKS answered a create with, once it is ACTIVE, which is when
     * CloudFormation reports it complete. One that ends in another status fails with the issues its health gives.
     */
    static <T> T active(String type, String id, T made, Supplier<T> read, Function<T, Object> status,
                        Function<T, Object> health) {
        T done = settled(type.substring(type.lastIndexOf(':') + 1) + " " + id, TIMEOUT, made, read,
                state -> "CREATING".equals(String.valueOf(status.apply(state))));
        String reached = String.valueOf(status.apply(done));
        if (!"ACTIVE".equals(reached)) {
            throw new AwsException("NotStabilized", "Resource of type '" + type + "' with identifier '" + id
                    + "' did not stabilize: it is " + reached + "." + issues(health.apply(done)), 400);
        }
        return done;
    }

    /** The issues of a resource's health, worded as CloudFormation shows them; empty when it gives none. */
    private static String issues(Object health) {
        List<String> issues = MAPPER.valueToTree(health).path("issues").valueStream()
                .map(issue -> "Issue(Code=" + text(issue, "code") + ", Message=" + text(issue, "message")
                        + ", ResourceIds=" + texts(issue, "resourceIds") + ")").toList();
        return issues.isEmpty() ? "" : " " + issues;
    }

    /** What {@code read} answers for {@code what} once {@code changing} no longer holds of it. */
    static <T> T settled(String what, Supplier<T> read, Predicate<T> changing) {
        return settled(what, TIMEOUT, read, changing);
    }

    /** As above, for a change that takes up to {@code timeout}. */
    static <T> T settled(String what, Duration timeout, Supplier<T> read, Predicate<T> changing) {
        return settled(what, timeout, read.get(), read, changing);
    }

    private static <T> T settled(String what, Duration timeout, T first, Supplier<T> read, Predicate<T> changing) {
        Instant deadline = Instant.now().plus(timeout);
        T state = first;
        while (true) {
            if (!changing.test(state)) {
                return state;
            }
            if (Instant.now().isAfter(deadline)) {
                throw new AwsException("NotStabilized", "The EKS " + what + " did not become ready in "
                        + timeout.toMinutes() + " minutes.", 400);
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for the EKS " + what, e);
            }
            state = read.get();
        }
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
        Set<String> touched = Ec2Tags.touched(owned, tags);
        Map<String, String> current = new HashMap<>(eks().listTagsForResource(arn));
        snapshot.put("arn", arn).put("region", ctx.region());
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        Ec2Tags.snapshotOwned(snapshot, owned, tags, current, r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, NOTHING, () -> undo(snapshot), () -> {
            if (!ctx.changesTagsAlone(r)) {
                settings.run();
            }
            if (!ctx.leavesTags(r)) {
                retag(arn, MovedTags.dropped(touched, tags), ctx.givenTags(r, tags), current, ctx.region());
            }
        });
    }

    private void undo(JsonNode snapshot) {
        if (!CfnRollback.takeTagsAlone(snapshot)) {
            restore(snapshot);
        }
        String arn = JsonNodes.asText(snapshot.path("arn"));
        List<String> touched = snapshot.path("touched").valueStream().map(JsonNodes::asText).toList();
        retag(arn, touched, CfnRollback.snapshotTags(snapshot), eks().listTagsForResource(arn),
                JsonNodes.asText(snapshot.path("region")));
    }

    /** Writes only what differs, so that an update asks for no permission it does not need. */
    private void retag(String arn, Collection<String> managed, Map<String, String> desired,
                       Map<String, String> current, String region) {
        Map<String, String> written = new HashMap<>(desired);
        written.entrySet().removeIf(tag -> Objects.equals(tag.getValue(), current.get(tag.getKey())));
        List<String> dropped = managed.stream()
                .filter(key -> !desired.containsKey(key) && current.containsKey(key)).toList();
        CfnRollback.reconcileTags(dropped, written, keys -> untag(arn, keys, region), tags -> tag(arn, tags, region));
    }

    /**
     * The name of a member whose template may leave it out: {@code declared}, or else the last part of the physical id
     * of the member the update keeps, or a generated one.
     */
    static String memberName(String declared, StackResource r, ProvisionContext ctx, Start start) {
        if (declared != null) {
            return declared;
        }
        return start.keeps() ? AwsArnUtils.afterLastSlash(start.priorId())
                : ctx.generatePhysicalName(r.getLogicalId(), MAX_GENERATED_NAME, false);
    }

    /** Whether the update gives the property another value, dropping it included. */
    static boolean changed(PropertyChanges changes, String name, ProvisionContext ctx) {
        return EksCfnProvisioner.changed(changes, name, ctx);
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
