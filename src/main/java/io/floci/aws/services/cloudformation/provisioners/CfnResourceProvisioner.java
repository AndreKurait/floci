package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerAccess;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CloudFormationDriftSnapshot;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.LongNode;
import tools.jackson.databind.node.StringNode;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Provisions and deletes the CloudFormation resource types for a single service. Implementations
 * inject only
 * the service they wrap and are discovered via CDI by {@link CloudFormationResourceRegistry}.
 *
 * <p>{@code provision} mutates the passed {@link StackResource} in place — setting its physical
 * id and populating its attributes for {@code Fn::GetAtt} — exactly as the original per-type
 * methods did. {@code resource.getResourceType()} disambiguates when a provisioner serves more
 * than one type.
 */
public interface CfnResourceProvisioner {

    Set<String> resourceTypes();

    /** Only a real provider read can qualify drift; unimplemented readers must not report IN_SYNC. */
    default CfnDriftProjection readDrift(CloudFormationDriftSnapshot.Resource resource, JsonNode properties,
                                        String account, String region) {
        throw new AwsException("ValidationError", "Drift detection is not implemented for " + resource.type(), 400);
    }

    /** Ref can expose one part of a resource's compound physical identity. */
    default String referenceValue(String physicalId) {
        return physicalId;
    }

    /**
     * Replacement rules that the registry schema does not have, because they depend on the deployed and the desired
     * properties, which may still contain unresolved expressions. This read-only preview cannot override unconditional
     * create-only schema properties.
     */
    default Map<String, CfnReplacement> conditionalReplacements(String resourceType, JsonNode priorProperties,
                                                                JsonNode properties) {
        return Map.of();
    }

    /** Public CFN responses can expose one part of an internally compound physical identity. */
    default String publicPhysicalId(String physicalId) {
        return physicalId;
    }

    /** GetAtt attributes the registry schema types as integers, by resource type. */
    default Map<String, Set<String>> integerAttributes() {
        return Map.of();
    }

    /** GetAtt attributes the registry schema types as objects or arrays, stored as JSON text, by resource type. */
    default Map<String, Set<String>> jsonAttributes() {
        return Map.of();
    }

    /**
     * GetAtt attributes the registry schema types as arrays of strings, stored as comma-separated text, by resource
     * type. An empty text is an empty list. They reach a template as a list, as {@code Fn::GetAtt} gives them on
     * CloudFormation, where a custom resource's property keeps them as a JSON array and a scalar context refuses them.
     */
    default Map<String, Set<String>> commaListAttributes() {
        return Map.of();
    }

    /** The JSON type of a stored GetAtt value; most resource attributes are strings. */
    default JsonNode attributeValue(String resourceType, String attributeName, String value) {
        if (commaListAttributes().getOrDefault(resourceType, Set.of()).contains(attributeName)) {
            return StoredJson.MAPPER.valueToTree(
                    value == null || value.isEmpty() ? List.of() : List.of(value.split(",", -1)));
        }
        if (integerAttributes().getOrDefault(resourceType, Set.of()).contains(attributeName)) {
            return LongNode.valueOf(Long.parseLong(value));
        }
        if (jsonAttributes().getOrDefault(resourceType, Set.of()).contains(attributeName)) {
            try {
                return StoredJson.MAPPER.readTree(value);
            } catch (JacksonException e) {
                throw new IllegalStateException("Invalid stored " + resourceType + " attribute " + attributeName, e);
            }
        }
        if (commaListAttributes().getOrDefault(resourceType, Set.of()).contains(attributeName)) {
            return StoredJson.MAPPER.valueToTree(value.isEmpty() ? List.of() : List.of(value.split(",")));
        }
        return StringNode.valueOf(value);
    }

    /**
     * The name a resource of {@code properties} that give it none is created under, made of {@code generated}, the one
     * the stack generates for it.
     */
    default String generatedName(String resourceType, JsonNode properties, String generated) {
        return generated;
    }

    void provision(StackResource resource, JsonNode properties, ProvisionContext ctx);

    /**
     * The identifier of the resource the account already has in the Region where a create is to make one with
     * {@code properties}, for a type whose create refuses it then; empty when there is none or the name is not known
     * yet. It is asked before a stack operation provisions anything, for the resources the operation adds. The default
     * looks nothing up, which leaves the refusal to the create.
     */
    default Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return Optional.empty();
    }

    /**
     * Whether the provisioner requires the right to every write for {@code resourceType} on its own, those of a delete
     * and a rollback too ({@link CfnResourceAccess#require}). What the handler of the type needs is not asked for then,
     * as only the provisioner knows when it writes nothing: to what is gone, or is another resource's by now.
     */
    default boolean requiresItsRequests(String resourceType) {
        return false;
    }

    /**
     * The parts of the properties of {@code resourceType}, as {@code Replicas[Region]/Tags} is one of each entry of a
     * list, for whose change the provisioner requires the requests itself. An update that changes nothing else needs
     * no other.
     */
    default Set<String> requiredParts(String resourceType) {
        return Set.of();
    }

    /**
     * Whether a create of {@code resourceType} writes over an entity that already has the physical ID, so that a
     * resource can take the entity another one of its stack leaves. The cleanup of the other one then keeps it.
     * Only for a type whose physical ID names one entity on its own.
     */
    default boolean writesOverExisting(String resourceType) {
        return false;
    }

    /**
     * The properties {@code properties} sets that are applied for other values of the resource only, so they have no
     * effect on this one: beside those that never have one, which {@link CfnIgnoredProperties} lists.
     */
    default List<String> ignoredProperties(String resourceType, JsonNode properties,
                                           CloudFormationTemplateEngine engine) {
        return List.of();
    }

    /** Read-only identifier properties accepted when importing an existing resource. */
    default Set<String> importIdentifiers(String resourceType) {
        return Set.of();
    }

    /** Reads an existing entity and sets its reference attributes without changing the entity. */
    default void importResource(StackResource resource, JsonNode properties, Map<String, String> identifiers,
                                ProvisionContext ctx) {
        throw new AwsException("ValidationError",
                "Resource import is not supported for " + resource.getResourceType(), 400);
    }

    /**
     * True when the service this provisioner wraps is turned off. {@link CloudFormationResourceRegistry}
     * then serves none of its types, so the dispatcher stubs them instead of provisioning them.
     */
    default boolean serviceDisabled() {
        return false;
    }

    /** The config property that turns this provisioner's service on, named in messages about it being off. */
    default String serviceEnabledFlag() {
        return null;
    }

    /** Reads missing output attributes without changing the physical entity or its lifecycle metadata. */
    default Map<String, String> recoverMissingAttributes(StackResource resource, String region, String accountId) {
        return Map.of();
    }

    /** Whether a stored resource lacks ownership metadata needed for its next lifecycle operation. */
    default boolean requiresOwnershipRecovery(StackResource resource) {
        return false;
    }

    /** Recovers metadata on a copy, using only the stack's previous template and resource identities. */
    default void recoverOwnership(StackResource resource, JsonNode properties, ProvisionContext context) {
        // Existing provisioners already retain their required ownership metadata.
    }

    /**
     * Why the stack operation being run may not delete {@code resource}, for a type whose resource provider schema does
     * not say what a delete needs; empty, the default, when it may.
     */
    default Optional<String> deleteRefusal(StackResource resource, String region) {
        return Optional.empty();
    }

    /**
     * The requests, besides the delete itself, that the delete of {@code resource} makes of other operations of the
     * service: the snapshot a {@code DeletionPolicy: Snapshot} takes of what it deletes. Each is an operation, as
     * {@link CfnResourceAccess#require} names it, with the body it is made with, or a list of the bodies of several; the
     * caller asks for them before anything is deleted, where access is checked. Empty, the default, for a delete that
     * makes none.
     */
    default Map<String, JsonNode> deleteRequests(StackResource resource, String region) {
        return Map.of();
    }

    /**
     * The {@code DeletionPolicy} AWS gives a resource of {@code resourceType} with these template properties when its
     * template sets none. Null, the default, for {@code Delete}, which is what almost every type gets.
     */
    default String defaultDeletionPolicy(String resourceType, JsonNode properties) {
        return null;
    }

    /** Most implementations delegate to {@code service.deleteX(physicalId, region)}. */
    default void delete(String resourceType, String physicalId, String region) {
        // no-op by default: some resource types have no backing delete
    }

    /**
     * Delete with the resource's create-time attributes in hand. Override this when the physical id
     * alone cannot identify what to delete — a lifecycle hook name is unique only within its Auto
     * Scaling group, for instance. The default drops to the id-only form above.
     */
    default void delete(StackResource resource, String region) {
        delete(resource.getResourceType(), resource.getPhysicalId(), region);
    }

    /**
     * Delete with the other resources of the stack in hand, for a type that leaves what another resource of the
     * stack took over, as a policy resource does when an update has moved its target to a new resource (see
     * {@link CfnWrittenPolicy}). The peers are those still in the stack; the default ignores them.
     */
    default void delete(StackResource resource, String region, Collection<StackResource> peers) {
        delete(resource, region);
    }

    /**
     * Whether two resources of one type and physical ID are one entity. The default takes them for two where their
     * templates name another parent, such as the user pool of a group.
     */
    default boolean isSameEntity(StackResource one, StackResource other) {
        return CfnHandlerAccess.mayNameOneEntity(one, other);
    }

    /**
     * Whether another of {@code stackResources}, the stack's resources as they are now, still
     * declares what this one made. The stack then drops the resource without deleting anything.
     * Asked for each resource a stack deletes, so only a type that looks at the others has them copied.
     */
    default boolean isDeclaredElsewhere(StackResource resource, String region,
                                        Supplier<Collection<StackResource>> stackResources) {
        return false;
    }

    /**
     * Restores the resource after a failed stack update, and returns whether it did.
     * The default rolls back a recorded replacement. {@code CloudFormationService} reports
     * "Rollback is not implemented" on false unless the type has a {@code replay} row in {@link CfnRollbackPolicy}.
     */
    default boolean rollbackUpdate(StackResource resource) {
        return ReplacementCleanup.rollback(resource, this::delete);
    }

    default boolean rollbackUpdate(StackResource resource, Consumer<StackEvent> progress) {
        return rollbackUpdate(resource);
    }

    /** As above, with the peers of {@link #delete(StackResource, String, Collection)} in hand. The default ignores them. */
    default boolean rollbackUpdate(StackResource resource, Consumer<StackEvent> progress, Collection<StackResource> peers) {
        return rollbackUpdate(resource, progress);
    }

    /**
     * What the records from which {@link #rollbackUpdate} undoes an update in place would say if they were taken now,
     * each under its attribute. By them a rollback leaves what the update did not change as it is by then, for which
     * nobody asked whether the caller may ({@link ChangedMembers}). Empty, the default, for a type that has no such
     * record now, or whose undo puts nothing else back.
     */
    default Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return Map.of();
    }

    /**
     * Whether what {@code resource} wrote to its place, as its physical ID and attributes name it, is still there.
     * Asked of one that a failed update moved and the rollback moved back, where its previous properties cannot be
     * written again. The default does not know.
     */
    default boolean holdsWhatItWrote(StackResource resource) {
        return false;
    }

    /**
     * Whether undoing the update of {@code resource} takes a value that its record may not hold, as a password, so
     * that it has to come from the previous template.
     */
    default boolean undoTakesPreviousProperties(StackResource resource) {
        return false;
    }

    /**
     * {@link #rollbackUpdate(StackResource)} where {@link #undoTakesPreviousProperties} says so, with the properties
     * the previous template gives the resource, for {@code ctx} to resolve.
     */
    default boolean rollbackUpdate(StackResource resource, JsonNode previousProperties, ProvisionContext ctx) {
        return rollbackUpdate(resource);
    }

    /**
     * Puts back what the create of {@code resource} found and changed, as that create is rolled back. False, the
     * default, when the create found nothing there, so the resource is deleted.
     */
    default boolean undoTakeover(StackResource resource, String region) {
        return false;
    }

    /** As above, with the peers of {@link #delete(StackResource, String, Collection)}. The default ignores them. */
    default boolean undoTakeover(StackResource resource, String region, Collection<StackResource> peers) {
        return undoTakeover(resource, region);
    }

    /**
     * Puts back what the stack had in the place of {@code resource} when it was last stable, as RollbackStack undoes
     * the updates since then, one of which added the resource: what its create found can be from another one of them.
     * True when that is back and there is nothing to delete. The default knows of nothing to put back.
     */
    default boolean putBackStableState(StackResource resource, String region, Collection<StackResource> peers) {
        return false;
    }

    /** The attribute that has what a create found and changed, until its rollback puts that back. */
    default String takeoverRecord() {
        return CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR;
    }

    /**
     * Removes what {@link #provision} created for {@code resource} before it failed with {@code failure}. The default
     * does nothing, for a provisioner that does so itself, as with {@link CfnRollback#guarded}.
     */
    default void undoFailedCreate(StackResource resource, ProvisionContext ctx, RuntimeException failure) {
    }

    /**
     * True when this provisioner keeps the failed update attempt's own identity and tracking for
     * its {@code rollbackUpdate}, so the engine must not restore the previous resource over it. An update that
     * writes keeps a record of its own first, never a constant: one is told from that of the update before by being
     * another string ({@link CfnHandlerWork#recordedNothing}).
     */
    default boolean retainsFailedUpdateState(StackResource resource) {
        return false;
    }

    /**
     * Whether an update that failed half way changed {@code resource} in place, and nothing here undoes it. The
     * rollback of the stack then runs {@link #rollbackUpdate}, as for an update that succeeded, so the attempt has to
     * carry what that takes. That is a record of its own, as with {@link #retainsFailedUpdateState}, also where the one
     * of the update before stays beside it: an update that has none of its own counts as one that wrote nothing.
     */
    default boolean leavesUndoToTheStack(StackResource resource) {
        return false;
    }

    /** Whether a prior failed rollback must be retried before even an outputs-only update commits. */
    default boolean requiresUpdateRecovery(StackResource resource) {
        return false;
    }

    /**
     * The physical id of the entity selected for replacement cleanup, or null when none is owed.
     * {@code CloudFormationService} announces it as DELETE_IN_PROGRESS
     * before the stack update is closed, and names it in the status reason when the delete fails.
     * The default selects from recorded replacements, honoring {@code UpdateReplacePolicy: Retain}
     * for displaced entities.
     */
    default String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    /**
     * Runs one attempt at deleting the displaced entity, after the stack update has committed.
     * Called again for each retry, so the attempt count and the last failure live on the resource
     * rather than in the caller. The default processes recorded replacements using {@link #delete(String, String, String)}.
     */
    default UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    /** As above, with the peers of {@link #delete(StackResource, String, Collection)} in hand. The default ignores them. */
    default UpdateCleanupResult completeUpdate(StackResource resource, Collection<StackResource> peers) {
        return completeUpdate(resource);
    }

    /**
     * Deletes entities displaced by an unfinished update before the stack itself is deleted.
     * The default uses normal replacement cleanup. A provisioner may distinguish this operation
     * from committing an update when it still carries configuration needed for rollback.
     */
    default UpdateCleanupResult completeDeleteCleanup(StackResource resource) {
        return completeUpdate(resource);
    }

    /** As {@link #completeDeleteCleanup(StackResource)}, with the claiming peers of the resource. */
    default UpdateCleanupResult completeDeleteCleanup(StackResource resource, Collection<StackResource> peers) {
        return completeDeleteCleanup(resource);
    }

    /**
     * What {@link #completeUpdate} and {@link #completeDeleteCleanup} delete by a record of the provisioner's own: what
     * an update replaced, as {@link #delete(StackResource, String)} takes it. Empty, the default, where there is none
     * or {@link ReplacementCleanup} has the record, and where {@code UpdateReplacePolicy} keeps it.
     */
    default Optional<StackResource> owedDelete(StackResource resource) {
        return Optional.empty();
    }

    /** Drops the record of {@link #owedDelete}, once the stack has taken over what it names to delete it later. */
    default void forgetOwedDelete(StackResource resource) {
        // ReplacementCleanup keeps its own until the entity is gone.
    }

    /**
     * What {@link #rollbackUpdate} deletes by a record of the provisioner's own, through
     * {@link UndeletedReplacement#undo}: the entity the update made in the place of another. Empty, the default, where
     * there is none or {@link ReplacementCleanup} has the record.
     */
    default Optional<StackResource> undoDeletes(StackResource resource) {
        return Optional.empty();
    }

    /**
     * Whether this update replaced the physical entity, so the stack has cleanup pending and enters
     * UPDATE_COMPLETE_CLEANUP_IN_PROGRESS. The default checks for recorded displaced entities.
     */
    default boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    /**
     * Whether a resource of {@code resourceType} takes the physical id of the resource it depends
     * on as its own, as a bucket policy takes its bucket's name. The stack then deletes one left
     * behind before whatever else holds that id. The default is no.
     */
    default boolean takesParentPhysicalId(String resourceType) {
        return false;
    }

    /**
     * Whether a prefix of a {@code resourceType} physical id, up to a {@code /}, {@code :} or
     * {@code |}, can be the physical id of the resource it belongs to, as {@code function|sid} is
     * a Lambda permission's. The stack then deletes one left behind before that resource. The
     * default is yes; a type whose id only joins parts of its own identity says no.
     */
    default boolean idPrefixCanNameParent(String resourceType) {
        return true;
    }

    /**
     * Drops the bookkeeping the replacement cleanup kept on the resource, once the displaced entity
     * is gone or its deletion is given up on. The default preserves entries with attempts left.
     */
    default void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    /**
     * Drops what {@link #rollbackUpdate} undoes the last update of the resource from. That one is done, and what it set
     * is not taken back by the rollback of a later one. What is still owed a delete stays.
     */
    default void forgetUndo(StackResource resource) {
    }

    /**
     * Ends the resource's part of an update that another resource failed and that stays as it is. Nothing it replaced
     * is deleted, as the stack may still go back to that: the next update that gets through owes the delete, or the
     * stack's delete does. The default is for a record that {@link #clearUpdate} leaves with what is still owed.
     */
    default void oweReplaced(StackResource resource) {
        clearUpdate(resource);
    }

    /**
     * Drops completed replacement cleanup during stack deletion. The default preserves the normal
     * cleanup behavior; an override may keep rollback configuration until the managed entity is
     * successfully deleted.
     */
    default void clearDeleteCleanup(StackResource resource) {
        clearUpdate(resource);
    }

    /**
     * Carries additive tracking a failed update discovered onto the last known-good resource
     * metadata CloudFormation restores: entities the failed attempt created but could not remove,
     * so they are not orphaned, and the snapshot of an undo the attempt could not complete, so a
     * ContinueUpdateRollback can try it again, or report again that it cannot. Only additive
     * tracking belongs here; committed resource state must not be overwritten. The default has
     * none to carry.
     */
    default void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        // no-op by default: only a provisioner with tracking of its own to carry (generated
        // sub-resources, cleanup entries, an undo snapshot) needs this
    }

    /** Keeps the mapper private, which an interface field cannot be. */
    final class StoredJson {
        private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

        private StoredJson() {
        }
    }
}
