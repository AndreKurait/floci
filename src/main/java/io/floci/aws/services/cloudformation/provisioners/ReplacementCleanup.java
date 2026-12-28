package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnHandlerAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * The replacement lifecycle for provisioners whose replacing update simply creates the new entity
 * and leaves the displaced one to be dealt with later: deleted once the stack update commits, the
 * shape CloudFormation gives every replacement (DELETE_IN_PROGRESS on the old physical id after
 * UPDATE_COMPLETE_CLEANUP_IN_PROGRESS, three attempts, {@code UpdateReplacePolicy: Retain} keeps it),
 * or put back when a later resource fails the update and it rolls back.
 *
 * <p>The record on the resource lists every entity owed a delete, not only the one this update
 * displaced: a replacement whose rollback could not delete it stays listed, so a retried rollback,
 * the next committed update or the stack delete removes it instead of it being forgotten. The prior
 * entity's id and attributes are kept beside the list only while this update's replacement can
 * still be rolled back.
 *
 * <p>An entity owed a delete is known by its physical id, which for many types is a name. What tells it from one
 * somebody makes under that name after removing it is kept beside it ({@link #keepIdentities}), and an entity that is
 * another one by the time it would be deleted or taken back stays as it is ({@link #leaveRemade}).
 *
 * <p>{@code PipesCfnProvisioner} carries its own richer record because it also snapshots the
 * entity's configuration for in-place rollback; this is the plain version for types without one.
 * A provisioner calls {@link #record} at the end of a successful {@code provision} and delegates
 * the cleanup hooks and {@link #rollback} here. For an {@code engine} row in {@code replacement-policy.tsv},
 * the dispatcher makes that call once the provisioner returns from an update.
 */
public final class ReplacementCleanup {

    private static final Logger LOG = Logger.getLogger(ReplacementCleanup.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final int MAX_ATTEMPTS = UpdateCleanupResult.MAX_ATTEMPTS;
    /** On an entity owed a delete: what {@link CfnEntityIdentities} tells it by. */
    private static final String IDENTITY = "identity";
    /** The same for the replacement of the update being run, which nothing lists while it is the live entity. */
    private static final String REPLACEMENT_IDENTITY = "replacementIdentity";

    /**
     * The hidden records that say what the stack gave the entity, or how it deletes or names it. The next update
     * compares the template with them, so they must be those of the entity the resource names.
     */
    private static final Set<String> ENTITY_RECORDS = Set.of(
            AthenaCfnProvisioner.RECURSIVE_DELETE_ATTR,
            CfnHandlerAccess.IDENTIFIER_ATTR,
            CfnPassedRoles.PASSED_ROLES_ATTR,
            CfnRollback.ECR_EMPTY_ON_DELETE_ATTR,
            CfnWrittenPolicy.CLAIMS_ATTR,
            CodePipelineCfnProvisioner.DISABLED_STAGES_ATTR,
            DynamoDbCfnProvisioner.APPLIED_POLICY_ATTR,
            DynamoDbCfnProvisioner.APPLIED_STREAM_POLICY_ARN_ATTR,
            DynamoDbCfnProvisioner.APPLIED_STREAM_POLICY_ATTR,
            Ec2NetworkCfnProvisioner.EIP_ASSOCIATED_ATTR,
            Ec2SecurityGroupCfnProvisioner.EGRESS_RULES_ATTR,
            Ec2SecurityGroupCfnProvisioner.INGRESS_RULES_ATTR,
            ElastiCacheServerlessCfnProvisioner.CREATE_ONLY_ATTR,
            ElbClassicCfnPolicies.MANAGED,
            EmrCfnProvisioner.CLUSTER_APPLIED_ATTR,
            EmrCfnProvisioner.CLUSTER_SHAPE_ATTR,
            IamAccessKeyCfnProvisioner.SERIAL_ATTR,
            IamRoleCfnProvisioner.INLINE_NAMES_ATTR,
            IamRoleCfnProvisioner.MANAGED_ARNS_ATTR,
            IamUserCfnProvisioner.GROUPS_ATTR,
            IamUserCfnProvisioner.USER_ID_ATTR,
            KmsReplicaKeyCfnProvisioner.PENDING_WINDOW_ATTR,
            LambdaVersionAliasCfnProvisioner.FOUND_ATTR,
            RedshiftServerlessCfnProvisioner.FINAL_SNAPSHOT_ATTR,
            RedshiftServerlessCfnProvisioner.RESTORED_FROM_ATTR,
            TransferCfnProvisioner.TEMPLATE_SSH_KEYS);

    /** Deletes a displaced entity; the caller's own idempotent delete arm. */
    @FunctionalInterface
    interface Deleter {
        void delete(String resourceType, String physicalId, String region);

        /** As above, with the attributes the entity had in the stack, for a type that needs them to find it. */
        default void delete(StackResource entity, String region) {
            delete(entity.getResourceType(), entity.getPhysicalId(), region);
        }

        /** A provisioner's delete of a resource with its attributes, for a type whose physical ID alone does not do. */
        static Deleter ofResource(BiConsumer<StackResource, String> delete) {
            return new Deleter() {
                @Override
                public void delete(String resourceType, String physicalId, String region) {
                    delete(entity(resourceType, physicalId, Map.of()), region);
                }

                @Override
                public void delete(StackResource entity, String region) {
                    delete.accept(entity, region);
                }
            };
        }
    }

    private static StackResource entity(String resourceType, String physicalId, Map<String, String> attributes) {
        StackResource entity = new StackResource();
        entity.setResourceType(resourceType);
        entity.setPhysicalId(physicalId);
        entity.getAttributes().putAll(attributes);
        return entity;
    }

    /** Why the stack operation being run may not delete an entity, whose attributes are given as far as known. */
    @FunctionalInterface
    interface Refusal {
        Optional<String> of(String resourceType, String physicalId, Map<String, String> attributes);
    }

    private ReplacementCleanup() {
    }

    /**
     * Records the entity this update displaced when the provision left the resource with a new
     * physical id. Call after the new entity exists, with the attributes the resource carried
     * before {@code provision} overwrote them: they are what {@link #rollback} puts back. A
     * provision that replaced nothing drops the rollback fields but keeps any entity an earlier
     * failed rollback left owed a delete. A dispatcher stub's id is never listed, because a stub
     * created nothing, but a stub migration that kept the stub's id still keeps the rollback fields,
     * because the entity under that id is the one this update created.
     */
    static void record(StackResource r, ProvisionContext ctx, Map<String, String> attributesBeforeProvision) {
        record(r, ctx, attributesBeforeProvision,
                ctx.isUpdate() && !ctx.priorPhysicalId().equals(r.getPhysicalId()));
    }

    /**
     * Records a replacement the provisioner decided on, for a type whose replacement can keep its
     * physical id. One that kept it is rolled back by restoring the prior attributes and displaces
     * nothing: as on AWS, the old entity is not deleted when the physical id did not change.
     */
    static void record(StackResource r, ProvisionContext ctx, Map<String, String> attributesBeforeProvision,
                       boolean replaced) {
        record(r, ctx, attributesBeforeProvision, replaced, true);
    }

    /**
     * Records a replacement the provisioner decided on, spelling out whether this update created the
     * entity under the new physical id. {@code replacementCreated} is false when that entity already
     * existed and the provision only took it over, the way SNS's idempotent {@code Subscribe} answers
     * for an endpoint that is subscribed to the topic already. The prior entity is still displaced, so a
     * committed update deletes it, but {@link #rollback} points the resource back without deleting an
     * entity this update never created.
     */
    static void record(StackResource r, ProvisionContext ctx, Map<String, String> attributesBeforeProvision,
                       boolean replaced, boolean replacementCreated) {
        ObjectNode cleanup = readOrEmpty(r);
        cleanup.remove("priorPhysicalId");
        cleanup.remove("undeletedReplacement");
        cleanup.remove("priorAttributes");
        cleanup.remove(REPLACEMENT_IDENTITY);
        cleanup.put("region", ctx.region());
        String prior = ctx.priorPhysicalId();
        boolean priorIsStub = CfnResourceDispatcher.isStub(prior, attributesBeforeProvision);
        if (ctx.isUpdate() && (replaced || priorIsStub)) {
            cleanup.put("priorPhysicalId", prior);
            ObjectNode priorAttributes = cleanup.putObject("priorAttributes");
            attributesBeforeProvision.forEach((key, value) -> {
                if (restoredOnRevert(key) && value != null) {
                    priorAttributes.put(key, value);
                }
            });
            if (ctx.passedRoles() != null) {
                ctx.passedRoles().putFormer(priorAttributes);
            }
            if (!priorIsStub && !prior.equals(r.getPhysicalId())) {
                addDisplaced(cleanup, prior, r.getResourceType(), ctx.region(), true, attributesBeforeProvision, null);
            }
        }
        if (replaced && !replacementCreated) {
            cleanup.put("replacementPreexisting", true);
        } else {
            cleanup.remove("replacementPreexisting");
        }
        write(r, cleanup);
    }

    /**
     * Has {@code create} make the entity that replaces the one {@code r} names, on a resource that knows nothing of
     * the old one, and gives {@code r} what it published. A create that fails leaves {@code r} as it was; what it made
     * and could not take away again is owed a delete.
     */
    static void replace(StackResource r, ProvisionContext ctx, Consumer<StackResource> create) {
        StackResource replacement = new StackResource();
        replacement.setLogicalId(r.getLogicalId());
        replacement.setResourceType(r.getResourceType());
        try {
            create.accept(replacement);
        } catch (RuntimeException e) {
            mergeDisplaced(r, replacement);
            if ("true".equals(replacement.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR))) {
                recordOrphan(r, replacement.getPhysicalId(), r.getResourceType(), ctx.region(),
                        replacement.getAttributes());
                Throwable[] undone = e.getSuppressed();
                CfnRollback.reportLeftover(ctx, replacement.getPhysicalId(),
                        undone.length == 0 ? e : undone[undone.length - 1]);
            }
            throw e;
        }
        r.setPhysicalId(replacement.getPhysicalId());
        r.getAttributes().keySet().removeIf(ReplacementCleanup::restoredOnRevert);
        r.getAttributes().putAll(replacement.getAttributes());
    }

    /**
     * Undoes this update's replacement when a later resource failed the stack update: the resource
     * names the prior entity again, with the attributes it had, and the replacement is deleted. The
     * prior entity was displaced, never changed, so nothing is written to it. A stub migration that
     * kept the stub's id still has its entity deleted, because the restored stub created nothing.
     *
     * <p>The prior leaves the delete list before the replacement's delete is attempted: it is
     * standing again, and a resource still owing its delete would put it on the next cleanup's list.
     * A replacement whose delete fails is listed in its place, never retained (a failed update
     * created it), so the next committed update or the stack delete removes it, and the failure
     * propagates so the stack reports it: {@link CfnResourceDispatcher} takes the rollback as done then, as
     * {@link #undeletedByRollback} tells it. Returns false when this update replaced nothing, which
     * leaves the engine's handling of in-place updates unchanged.
     *
     * <p>A replacement this update did not create is left standing: the resource points back to the
     * prior entity, and the entity under the new id, whether another resource created it or it was
     * already owned, is never touched by a rollback this update did not make.
     */
    static boolean rollback(StackResource r, Deleter deleter) {
        ObjectNode cleanup = read(r);
        boolean kept = cleanup != null && cleanup.remove("replacementKept") != null;
        if (cleanup != null) {
            cleanup.remove("deleteFailed");
        }
        String undeleted = cleanup == null ? null : JsonNodes.asText(cleanup.path("undeletedReplacement"), null);
        if (undeleted != null) {
            JsonNode owed = null;
            for (JsonNode entry : cleanup.path("displaced")) {
                if (undeleted.equals(JsonNodes.asText(entry.path("physicalId"), null))) {
                    owed = entry;
                }
            }
            if (owed == null || kept) {
                cleanup.remove("undeletedReplacement");
                write(r, cleanup);
                return true;
            }
            return deleteReplacement(r, cleanup, deleter, JsonNodes.asText(owed.path("resourceType"), r.getResourceType()),
                    undeleted, attributes(owed.path("attributes")), JsonNodes.asText(owed.path(IDENTITY), null));
        }
        if (cleanup == null || JsonNodes.asText(cleanup.path("priorPhysicalId"), null) == null) {
            return false;
        }
        String prior = JsonNodes.asText(cleanup.path("priorPhysicalId"));
        String replacement = r.getPhysicalId();
        Map<String, String> attempted = new HashMap<>(r.getAttributes());
        r.setPhysicalId(prior);
        Iterator<String> keys = r.getAttributes().keySet().iterator();
        while (keys.hasNext()) {
            if (restoredOnRevert(keys.next())) {
                keys.remove();
            }
        }
        cleanup.path("priorAttributes").properties().iterator()
                .forEachRemaining(e -> r.getAttributes().put(e.getKey(), JsonNodes.asText(e.getValue())));
        boolean replacementPreexisting = JsonNodes.asBoolean(cleanup.path("replacementPreexisting"), false);
        cleanup.remove("priorPhysicalId");
        cleanup.remove("priorAttributes");
        cleanup.remove("replacementPreexisting");
        String identity = JsonNodes.asText(cleanup.path(REPLACEMENT_IDENTITY), null);
        cleanup.remove(REPLACEMENT_IDENTITY);
        removeDisplaced(cleanup, prior);
        if (kept) {
            addDisplaced(cleanup, replacement, r.getResourceType(), region(cleanup), false, attempted, identity);
        }
        write(r, cleanup);
        if (replacementPreexisting || kept) {
            return true;
        }
        if (prior.equals(replacement) && !CfnResourceDispatcher.isStub(prior, r.getAttributes())) {
            return true;
        }
        return deleteReplacement(r, cleanup, deleter, r.getResourceType(), replacement, attempted, identity);
    }

    /** The replacement {@link #rollback} would delete, or null when it deletes none. */
    static String rollbackDeletes(StackResource r) {
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return null;
        }
        String undeleted = JsonNodes.asText(cleanup.path("undeletedReplacement"), null);
        if (undeleted != null) {
            return owedPhysicalIds(r).contains(undeleted) ? undeleted : null;
        }
        String prior = JsonNodes.asText(cleanup.path("priorPhysicalId"), null);
        if (prior == null || JsonNodes.asBoolean(cleanup.path("replacementPreexisting"), false)) {
            return null;
        }
        return prior.equals(r.getPhysicalId())
                && !CfnResourceDispatcher.isStub(prior, attributes(cleanup.path("priorAttributes")))
                ? null : r.getPhysicalId();
    }

    /**
     * Has the next {@link #rollback} leave the replacement it would delete standing, owed to the next committed update
     * or the stack delete, for a stack operation that may not delete it.
     */
    static void keepReplacement(StackResource r) {
        ObjectNode cleanup = read(r);
        cleanup.put("replacementKept", true);
        write(r, cleanup);
    }

    /**
     * Whether a revert puts back the prior value of an attribute: the public ones, and the hidden
     * {@link CfnRollback#USES_ATTR_PREFIX} ones, which describe the entity as the public ones do.
     * So are the {@code __Floci...TagKeys} records of the tag keys the stack owns, which name the
     * live entity's tags as {@link Ec2Tags#recordKeys} writes them, and the {@link #ENTITY_RECORDS}.
     * Other {@code __Floci} keys are rollback bookkeeping that outlives the revert.
     */
    static boolean restoredOnRevert(String key) {
        return !key.startsWith("__Floci") || key.startsWith(CfnRollback.USES_ATTR_PREFIX)
                || key.endsWith("TagKeys") || ENTITY_RECORDS.contains(key);
    }

    /**
     * The replacement that {@link #rollback} just failed to delete, or null when it failed otherwise or has not. One
     * under the physical ID of the resource is what that has, so it is not among them.
     */
    static String undeletedByRollback(StackResource r) {
        ObjectNode cleanup = read(r);
        if (cleanup == null || !cleanup.has("deleteFailed")) {
            return null;
        }
        String undeleted = JsonNodes.asText(cleanup.path("undeletedReplacement"), null);
        return Objects.equals(undeleted, r.getPhysicalId()) ? null : undeleted;
    }

    /**
     * Has the rollback fail over the delete that {@link #rollback} just tried: with it, the provisioner puts back
     * something that was there before the update, and that is what is missing now.
     */
    static void failRollback(StackResource r) {
        ObjectNode cleanup = read(r);
        if (cleanup != null && cleanup.remove("deleteFailed") != null) {
            write(r, cleanup);
        }
    }

    /** Has the next {@link #rollback} delete {@code physicalId} first, which it owes and has left standing. */
    static void retryDelete(StackResource r, String physicalId) {
        ObjectNode cleanup = readOrEmpty(r);
        cleanup.put("undeletedReplacement", physicalId);
        write(r, cleanup);
    }

    /** Deletes a rolled-back replacement; one whose delete throws stays owed and named for the retry. */
    private static boolean deleteReplacement(StackResource r, ObjectNode cleanup, Deleter deleter,
                                             String resourceType, String replacement,
                                             Map<String, String> attributes, String identity) {
        try {
            deleter.delete(entity(resourceType, replacement, attributes), region(cleanup));
        } catch (RuntimeException deleteFailure) {
            addDisplaced(cleanup, replacement, resourceType, region(cleanup), false, attributes, identity);
            cleanup.put("undeletedReplacement", replacement);
            cleanup.put("deleteFailed", true);
            write(r, cleanup);
            throw deleteFailure;
        }
        removeDisplaced(cleanup, replacement);
        cleanup.remove("undeletedReplacement");
        write(r, cleanup);
        return true;
    }

    /**
     * Ends the retry a failed rollback left for the replacement it could not delete, as one of an older
     * Floci does. Only ContinueUpdateRollback retries that delete, and a new update reaches the resource only once
     * one skipped it, so the dispatcher calls this as an update starts: otherwise rolling back an
     * attempt that failed before {@link #record} would retry the earlier delete instead of undoing
     * the attempt. The replacement stays listed, so the next committed update or the stack delete
     * still removes it.
     */
    static void endRollbackRetry(StackResource r) {
        ObjectNode cleanup = read(r);
        if (cleanup != null && cleanup.remove("undeletedReplacement") != null) {
            cleanup.remove("deleteFailed");
            write(r, cleanup);
        }
    }

    /** Whether {@link #rollback} deletes a replacement that an undo before it could not. */
    static boolean retriesDelete(StackResource r) {
        ObjectNode cleanup = read(r);
        return cleanup != null && cleanup.hasNonNull("undeletedReplacement");
    }

    /** Current rollback work, distinct from deletes a skipped earlier attempt still owes. */
    static boolean hasRollbackState(StackResource r) {
        ObjectNode cleanup = read(r);
        return cleanup != null && (JsonNodes.asText(cleanup.path("priorPhysicalId"), null) != null
                || JsonNodes.asText(cleanup.path("undeletedReplacement"), null) != null);
    }

    static boolean hasReplacement(StackResource r) {
        ObjectNode cleanup = read(r);
        return cleanup != null && cleanup.path("displaced").size() > 0;
    }

    /** Whether the resource with these attributes still owes the entity of this id a delete. */
    static boolean owesDelete(Map<String, String> attributes, String physicalId) {
        if (attributes == null) {
            return false;
        }
        StackResource resource = new StackResource();
        resource.setAttributes(new HashMap<>(attributes));
        return owedPhysicalIds(resource).contains(physicalId);
    }

    /**
     * Whether the resource itself still owes the entity of a type its id {@code names} a delete: one an earlier update
     * of it made or displaced and could not delete. A provision may take that one back, where any other that has the
     * name is somebody else's and is refused. An id of another type names another entity. One that nothing tells from
     * a later one, or that {@link #leaveRemade} could not read, may be somebody else's.
     */
    static boolean owes(StackResource r, Predicate<String> names) {
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return false;
        }
        boolean retain = "Retain".equals(r.getUpdateReplacePolicy());
        for (JsonNode entry : cleanup.path("displaced")) {
            if (isOwed(entry, null, retain) && entry.has(IDENTITY)
                    && JsonNodes.asInt(entry.path("cleanupAttempts"), 0) < MAX_ATTEMPTS
                    && names.test(JsonNodes.asText(entry.path("physicalId"), null))
                    && r.getResourceType().equals(JsonNodes.asText(entry.path("resourceType"), null))) {
                return true;
            }
        }
        return false;
    }

    /** The physical ids still owed a delete. */
    static Set<String> owedPhysicalIds(StackResource r) {
        Set<String> owed = new HashSet<>();
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return owed;
        }
        for (JsonNode entry : cleanup.path("displaced")) {
            String physicalId = JsonNodes.asText(entry.path("physicalId"), null);
            if (physicalId != null) {
                owed.add(physicalId);
            }
        }
        return owed;
    }

    /** What is known of an entity still owed a delete, as far as the request deleting it is decided by that. */
    static Map<String, String> owedAttributes(StackResource r, String physicalId) {
        ObjectNode cleanup = read(r);
        if (cleanup != null) {
            for (JsonNode entry : cleanup.path("displaced")) {
                if (physicalId.equals(JsonNodes.asText(entry.path("physicalId"), null))) {
                    return attributes(entry.path("attributes"));
                }
            }
        }
        return Map.of();
    }

    /**
     * The entity the cleanup is working on, or null when none is owed or {@code UpdateReplacePolicy:
     * Retain} keeps it. The engine announces one physical id per resource, so a resource owing more
     * than one names the one with the fewest attempts, the same entity {@link #complete} reports,
     * so the progress and failure events of one cleanup name the same thing.
     */
    static String cleanupPhysicalId(StackResource r) {
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return null;
        }
        JsonNode next = nextOwed(cleanup.path("displaced"), liveEntityId(r), "Retain".equals(r.getUpdateReplacePolicy()));
        return next == null ? null : JsonNodes.asText(next.path("physicalId"), null);
    }

    /**
     * The owed entry with the fewest attempts, ties by list order: the one the engine's retries are
     * still for. Skips the resource's live entity, which a stub has none of, and, under Retain, the
     * entities a committed replacement displaced.
     */
    private static JsonNode nextOwed(JsonNode displaced, String currentPhysicalId, boolean retain) {
        JsonNode next = null;
        for (JsonNode entry : displaced) {
            if (!isOwed(entry, currentPhysicalId, retain)) {
                continue;
            }
            if (next == null || JsonNodes.asInt(entry.path("cleanupAttempts"), 0) < JsonNodes.asInt(next.path("cleanupAttempts"), 0)) {
                next = entry;
            }
        }
        return next;
    }

    /**
     * Drops what the cleanup is done with: the record when nothing is owed any more, and otherwise
     * only the entries that used up their attempts. The engine calls this once the resource's
     * cleanup either completed or gave up, and giving up on one entity must not forget another
     * that still has attempts left; that one stays owed for the next committed update or the
     * stack delete.
     */
    static void clear(StackResource r) {
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return;
        }
        ArrayNode displaced = cleanup.withArray("displaced");
        ArrayNode kept = MAPPER.createArrayNode();
        for (JsonNode entry : displaced) {
            if (JsonNodes.asInt(entry.path("cleanupAttempts"), 0) < MAX_ATTEMPTS) {
                kept.add(entry);
            }
        }
        cleanup.set("displaced", kept);
        cleanup.remove("priorPhysicalId");
        cleanup.remove("priorAttributes");
        cleanup.remove(REPLACEMENT_IDENTITY);
        write(r, cleanup);
    }

    /**
     * Keeps what tells every entity owed a delete, and the replacement a rollback would delete, from one made later
     * under the same name. What was kept before stays: it names the entity the resource had.
     */
    static void keepIdentities(StackResource r, String accountId, CfnEntityIdentities identities) {
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return;
        }
        boolean told = false;
        for (JsonNode entry : cleanup.path("displaced")) {
            told |= keepIdentity((ObjectNode) entry, IDENTITY, identities,
                    JsonNodes.asText(entry.path("resourceType"), r.getResourceType()),
                    JsonNodes.asText(entry.path("physicalId"), null),
                    JsonNodes.asText(entry.path("region"), region(cleanup)), accountId);
        }
        String replacement = rollbackDeletes(r);
        if (replacement != null && replacement.equals(r.getPhysicalId())) {
            told |= keepIdentity(cleanup, REPLACEMENT_IDENTITY, identities, r.getResourceType(), replacement,
                    region(cleanup), accountId);
        }
        if (told) {
            cleanup.put("account", accountId);
            write(r, cleanup);
        }
    }

    private static boolean keepIdentity(ObjectNode record, String field, CfnEntityIdentities identities,
                                        String resourceType, String physicalId, String region, String accountId) {
        if (physicalId == null || record.has(field)) {
            return false;
        }
        Optional<String> identity = identities.of(resourceType, physicalId, region, accountId);
        identity.ifPresent(value -> record.put(field, value));
        return identity.isPresent();
    }

    /**
     * Why the entity of {@code physicalId}, which a cleanup or {@link #rollback} would delete, is left alone: it was
     * removed and another was made under its name since. Empty when it is the one the resource had, is gone or nothing
     * was kept to tell.
     *
     * @throws IllegalStateException when it cannot be read to tell
     */
    static Optional<String> remade(StackResource r, String physicalId, CfnEntityIdentities identities) {
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return Optional.empty();
        }
        // The live entity can have the id of one listed before it was made, which that one's identity does not tell.
        JsonNode record = cleanup;
        String field = REPLACEMENT_IDENTITY;
        if (!physicalId.equals(r.getPhysicalId())) {
            record = entryOf(cleanup, physicalId);
            field = IDENTITY;
        }
        String kept = JsonNodes.asText(record.path(field), null);
        return kept == null ? Optional.empty() : identities.replacedSince(kept,
                JsonNodes.asText(record.path("resourceType"), r.getResourceType()), physicalId,
                JsonNodes.asText(record.path("region"), region(cleanup)),
                JsonNodes.asText(cleanup.path("account"), null));
    }

    private static JsonNode entryOf(ObjectNode cleanup, String physicalId) {
        for (JsonNode entry : cleanup.path("displaced")) {
            if (physicalId.equals(JsonNodes.asText(entry.path("physicalId"), null))) {
                return entry;
            }
        }
        return MissingNode.getInstance();
    }

    /**
     * Takes off the delete list every entity that is not the one the resource had any more ({@link #remade}). One that
     * cannot be read to tell is not deleted either: {@link #complete} reports it with that reason.
     *
     * @return the physical ids of those taken off, each with the reason
     */
    static Map<String, String> leaveRemade(StackResource r, CfnEntityIdentities identities) {
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return Map.of();
        }
        Map<String, String> left = new LinkedHashMap<>();
        Map<String, String> unread = new HashMap<>();
        boolean retain = "Retain".equals(r.getUpdateReplacePolicy());
        for (JsonNode entry : cleanup.path("displaced")) {
            if (!isOwed(entry, liveEntityId(r), retain)) {
                continue;
            }
            String physicalId = JsonNodes.asText(entry.path("physicalId"));
            try {
                remade(r, physicalId, identities).ifPresent(reason -> left.put(physicalId, reason));
            } catch (IllegalStateException e) {
                unread.put(physicalId, e.getMessage());
            }
        }
        if (!left.isEmpty()) {
            release(r, left::containsKey);
        }
        if (!unread.isEmpty()) {
            refuse(r, (type, physicalId, attributes) -> Optional.ofNullable(unread.get(physicalId)));
        }
        return left;
    }

    /** Keeps failed-create orphans eligible for a later operation after this cleanup's bounded retries. */
    static void retainExhaustedOrphansForRetry(StackResource r, String ownedResourceType) {
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return;
        }
        for (JsonNode node : cleanup.path("displaced")) {
            if (ownedResourceType.equals(node.path("resourceType").asText(null))
                    && !node.path("retainable").asBoolean(false)
                    && node.path("cleanupAttempts").asInt(0) >= MAX_ATTEMPTS) {
                ((ObjectNode) node).put("cleanupAttempts", 0);
            }
        }
        write(r, cleanup);
    }

    private static void drop(StackResource r) {
        r.getAttributes().remove(CfnRollback.REPLACEMENT_CLEANUP_ATTR);
    }

    /**
     * Uses up the attempts of every entity {@code refusal} gives a reason for, so that {@link #complete} reports it
     * with that reason and does not delete it: asking again would be refused again.
     */
    static void refuse(StackResource r, Refusal refusal) {
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return;
        }
        boolean retain = "Retain".equals(r.getUpdateReplacePolicy());
        String liveEntityId = liveEntityId(r);
        String prior = JsonNodes.asText(cleanup.path("priorPhysicalId"), null);
        for (JsonNode entry : cleanup.path("displaced")) {
            if (!isOwed(entry, liveEntityId, retain)
                    || JsonNodes.asInt(entry.path("cleanupAttempts"), 0) >= MAX_ATTEMPTS) {
                continue;
            }
            String physicalId = JsonNodes.asText(entry.path("physicalId"));
            refusal.of(JsonNodes.asText(entry.path("resourceType"), r.getResourceType()), physicalId,
                    attributes(entry.has("attributes") || !physicalId.equals(prior) ? entry.path("attributes")
                            : cleanup.path("priorAttributes")))
                    .ifPresent(reason -> ((ObjectNode) entry).put("cleanupAttempts", MAX_ATTEMPTS)
                            .put("cleanupFailureReason", reason));
        }
        write(r, cleanup);
    }

    private static Map<String, String> attributes(JsonNode recorded) {
        Map<String, String> attributes = new HashMap<>();
        recorded.properties().forEach(entry -> attributes.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return attributes;
    }

    /** Takes what {@code heldByOthers} says another resource of the stack has by now off the delete list. */
    static void release(StackResource r, Predicate<String> heldByOthers) {
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return;
        }
        List<String> released = new ArrayList<>();
        for (JsonNode entry : cleanup.path("displaced")) {
            String physicalId = JsonNodes.asText(entry.path("physicalId"), null);
            if (physicalId != null && heldByOthers.test(physicalId)) {
                released.add(physicalId);
            }
        }
        released.forEach(physicalId -> removeDisplaced(cleanup, physicalId));
        write(r, cleanup);
    }

    /** Whether the cleanup deletes the entity: not the resource's live one, nor under Retain a displaced one. */
    private static boolean isOwed(JsonNode entry, String liveEntityId, boolean retain) {
        String physicalId = JsonNodes.asText(entry.path("physicalId"), null);
        return physicalId != null && !physicalId.equals(liveEntityId)
                && !(retain && JsonNodes.asBoolean(entry.path("retainable"), false));
    }

    /**
     * One delete attempt for every entity still owed one. An entity whose delete succeeds leaves
     * the list; one whose delete throws keeps its attempt count and last failure, so the caller's
     * retries continue where this one stopped and no entity is left untried because another kept
     * failing. The result reports the lowest attempt count among what remains: the engine retries
     * while that is below three, so it stops only once every remaining entity has used up its own
     * attempts. {@code UpdateReplacePolicy: Retain} keeps the entity a committed replacement
     * displaced, not a replacement a failed update created.
     */
    static UpdateCleanupResult complete(StackResource r, Deleter deleter) {
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return UpdateCleanupResult.notApplicable();
        }
        boolean retain = "Retain".equals(r.getUpdateReplacePolicy());
        String liveEntityId = liveEntityId(r);
        ArrayNode displaced = cleanup.withArray("displaced");
        ArrayNode remaining = MAPPER.createArrayNode();
        for (JsonNode node : displaced) {
            ObjectNode entry = (ObjectNode) node;
            if (!isOwed(entry, liveEntityId, retain)) {
                continue;
            }
            String physicalId = JsonNodes.asText(entry.path("physicalId"));
            int entryAttempts = JsonNodes.asInt(entry.path("cleanupAttempts"), 0);
            if (entryAttempts < MAX_ATTEMPTS) {
                try {
                    deleter.delete(entity(JsonNodes.asText(entry.path("resourceType"), r.getResourceType()), physicalId,
                            attributes(entry.path("attributes"))), JsonNodes.asText(entry.path("region"), null));
                    continue;
                } catch (RuntimeException deleteFailure) {
                    adoptNotesMadeDuringDelete(r, entry);
                    entryAttempts++;
                    entry.put("cleanupAttempts", entryAttempts);
                    entry.put("cleanupFailureReason", deleteFailure.getMessage());
                    LOG.warnv(deleteFailure, "Attempt {0} to delete replaced {1} of {2} failed",
                            entryAttempts, physicalId, r.getLogicalId());
                }
            }
            remaining.add(entry);
        }
        cleanup.set("displaced", remaining);
        write(r, cleanup);
        if (remaining.isEmpty()) {
            return new UpdateCleanupResult(true, true, firstDisplaced(displaced), 0, null);
        }
        // The result names the entity with the fewest attempts, the one the engine's retries are
        // still for and the one cleanupPhysicalId announced, so both events point at the same thing.
        JsonNode next = nextOwed(remaining, liveEntityId, retain);
        return new UpdateCleanupResult(true, false, JsonNodes.asText(next.path("physicalId"), null),
                JsonNodes.asInt(next.path("cleanupAttempts"), 0), JsonNodes.asText(next.path("cleanupFailureReason"), null));
    }

    /** A note a deleter made before it failed is on the stored record, which this pass is about to overwrite. */
    private static void adoptNotesMadeDuringDelete(StackResource r, ObjectNode entry) {
        ObjectNode stored = read(r);
        if (stored == null) {
            return;
        }
        for (JsonNode candidate : stored.path("displaced")) {
            if (entry.path("physicalId").equals(candidate.path("physicalId"))
                    && candidate.path("notes") instanceof ObjectNode notes) {
                entry.set("notes", notes);
                return;
            }
        }
    }

    private static String liveEntityId(StackResource r) {
        return CfnResourceDispatcher.isStub(r.getPhysicalId(), r.getAttributes()) ? null : r.getPhysicalId();
    }

    private static String firstDisplaced(ArrayNode displaced) {
        return displaced.isEmpty() ? null : JsonNodes.asText(displaced.get(0).path("physicalId"), null);
    }

    /**
     * Lists an entity this provision created and could not remove after a later step failed, so
     * the next committed update or the stack delete removes it instead of nothing ever trying
     * again. Never retainable: a failed update created it.
     */
    public static void recordOrphan(StackResource r, String physicalId, String resourceType, String region) {
        recordOrphan(r, physicalId, resourceType, region, Map.of());
    }

    /** @param attributes of the entity, as far as the request deleting it is decided by them */
    static void recordOrphan(StackResource r, String physicalId, String resourceType, String region,
                             Map<String, String> attributes) {
        ObjectNode cleanup = readOrEmpty(r);
        if (region != null) {
            cleanup.put("region", region);
        }
        addDisplaced(cleanup, physicalId, resourceType, region, false, attributes, null);
        write(r, cleanup);
    }

    /**
     * Carries the entities {@code from} owes a delete onto {@code into}, keeping their attempt
     * counts and regions and skipping ids {@code into} already lists or owns, of which it takes only what
     * tells the entity the attempt left under the id. The engine calls this through
     * {@code mergeFailedUpdateResourceTracking} when it restores the previous resource after a failed
     * update, so an orphan the attempt recorded is not lost with the attempt.
     */
    public static void mergeDisplaced(StackResource into, StackResource from) {
        ObjectNode source = read(from);
        if (source == null || source.path("displaced").size() == 0) {
            return;
        }
        ObjectNode target = readOrEmpty(into);
        if (JsonNodes.asText(target.path("region"), null) == null && JsonNodes.asText(source.path("region"), null) != null) {
            target.put("region", JsonNodes.asText(source.path("region")));
        }
        if (source.has("account")) {
            target.set("account", source.path("account"));
        }
        ArrayNode displaced = target.withArray("displaced");
        for (JsonNode entry : source.path("displaced")) {
            String physicalId = JsonNodes.asText(entry.path("physicalId"), null);
            if (physicalId == null || physicalId.equals(into.getPhysicalId())) {
                continue;
            }
            boolean present = false;
            for (JsonNode existing : displaced) {
                if (physicalId.equals(JsonNodes.asText(existing.path("physicalId"), null))) {
                    if (entry.has(IDENTITY)) {
                        ((ObjectNode) existing).set(IDENTITY, entry.path(IDENTITY));
                    }
                    present = true;
                    break;
                }
            }
            if (!present) {
                displaced.add(entry.deepCopy());
            }
        }
        write(into, target);
    }

    /**
     * Notes a fact about an entity this resource owes a delete that its delete needs and its public attributes do
     * not say. The note stays with the entity through retries and goes with it; an entity not owed takes none.
     */
    static void note(StackResource r, String physicalId, String name, String value) {
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return;
        }
        for (JsonNode entry : cleanup.path("displaced")) {
            if (physicalId.equals(JsonNodes.asText(entry.path("physicalId"), null))) {
                ObjectNode owed = (ObjectNode) entry;
                (owed.path("notes") instanceof ObjectNode notes ? notes : owed.putObject("notes")).put(name, value);
                write(r, cleanup);
                return;
            }
        }
    }

    /** What {@link #note} recorded for an entity owed a delete, or null when it holds none of that name. */
    static String noted(StackResource r, String physicalId, String name) {
        ObjectNode cleanup = read(r);
        if (cleanup == null) {
            return null;
        }
        for (JsonNode entry : cleanup.path("displaced")) {
            if (physicalId.equals(JsonNodes.asText(entry.path("physicalId"), null))) {
                return JsonNodes.asText(entry.path("notes").path(name), null);
            }
        }
        return null;
    }

    /**
     * @param attributes those the entity had, whose public ones and {@link CfnHandlerAccess#IDENTIFIER_ATTR} say what a
     *                   delete is allowed on ({@link #refuse})
     * @param identity what tells the entity, or null when {@link #keepIdentities} has yet to read it. An entity listed
     *                 already under the id was the resource's again since, so what told that one does not hold
     */
    private static void addDisplaced(ObjectNode cleanup, String physicalId, String resourceType, String region,
                                     boolean retainable, Map<String, String> attributes, String identity) {
        ArrayNode displaced = cleanup.withArray("displaced");
        for (JsonNode entry : displaced) {
            if (physicalId.equals(JsonNodes.asText(entry.path("physicalId"), null))) {
                identify((ObjectNode) entry, identity);
                return;
            }
        }
        ObjectNode entry = displaced.addObject();
        identify(entry, identity);
        entry.put("physicalId", physicalId);
        entry.put("resourceType", resourceType);
        entry.put("region", region);
        entry.put("retainable", retainable);
        entry.put("cleanupAttempts", 0);
        ObjectNode known = entry.putObject("attributes");
        attributes.forEach((name, value) -> {
            if ((!name.startsWith("__Floci") || name.equals(CfnHandlerAccess.IDENTIFIER_ATTR)) && value != null) {
                known.put(name, value);
            }
        });
    }

    private static void identify(ObjectNode entry, String identity) {
        if (identity == null) {
            entry.remove(IDENTITY);
        } else {
            entry.put(IDENTITY, identity);
        }
    }

    private static void removeDisplaced(ObjectNode cleanup, String physicalId) {
        ArrayNode displaced = cleanup.withArray("displaced");
        List<JsonNode> kept = new ArrayList<>();
        for (JsonNode entry : displaced) {
            if (!physicalId.equals(JsonNodes.asText(entry.path("physicalId"), null))) {
                kept.add(entry);
            }
        }
        displaced.removeAll();
        kept.forEach(displaced::add);
    }

    private static String region(ObjectNode cleanup) {
        return JsonNodes.asText(cleanup.path("region"), null);
    }

    private static void write(StackResource r, ObjectNode cleanup) {
        if (cleanup.path("displaced").size() == 0 && JsonNodes.asText(cleanup.path("priorPhysicalId"), null) == null) {
            drop(r);
            return;
        }
        r.getAttributes().put(CfnRollback.REPLACEMENT_CLEANUP_ATTR, cleanup.toString());
    }

    private static ObjectNode readOrEmpty(StackResource r) {
        ObjectNode cleanup = read(r);
        return cleanup == null ? MAPPER.createObjectNode() : cleanup;
    }

    private static ObjectNode read(StackResource r) {
        String raw = r.getAttributes().get(CfnRollback.REPLACEMENT_CLEANUP_ATTR);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(raw);
            return node.isObject() ? (ObjectNode) node : null;
        } catch (JacksonException e) {
            LOG.warnv("Unreadable replacement cleanup record on {0}, dropping it: {1}", r.getLogicalId(), e.getMessage());
            drop(r);
            return null;
        }
    }
}
