package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.QueryConstraintCheck;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.cloudformation.CfnHandlerRequests;
import io.floci.aws.services.cloudformation.CfnResolvedChanges;
import io.floci.aws.services.cloudformation.CloudFormationExecutionScope;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.Needed;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The per-provision context every resource handler drew from: the template engine (for resolving
 * intrinsic functions in properties) plus the region/account/stack it is being created in. The
 * helpers were lifted verbatim from the former CloudFormation monolith's private methods
 * so extracted provisioners produce byte-identical physical ids and resolved values.
 *
 * <p>{@code priorEngine} resolves {@code priorProperties} with the previous deployment's parameters,
 * conditions and mappings, and the physical ids and attributes the update started from. A value the
 * previous template took from a parameter, or from a resource this update replaces, reads as it was
 * then, and so does a {@code {{resolve:ssm:...}}} reference that the stack kept the value of. Any other
 * dynamic reference, an export or another stack's output still reads its current value. A
 * context built without one uses {@code engine} there, which reads such a value as this update
 * resolves it.
 *
 * <p>{@code updatePolicy} belongs to this operation; {@code priorUpdatePolicy} was resolved against
 * the previous deployment before the update began. Both travel with a copied context.
 *
 * <p>{@code passedRoles} decides {@link #passRoles}, and {@code handlerWork} {@link #requireCall} and
 * {@link #requireCreate}.
 *
 * <p>{@code updateReplacePolicy} is the {@code UpdateReplacePolicy} the template of this operation gives the
 * resource, null when it gives none: the resource still holds the previous template's until the update is done.
 *
 * <p>{@code refusesReplacement} is whether the operation runs with {@code DisableRollback}, for which "Immutable update
 * types aren't supported"
 * (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stack-failure-options.html). The engine refuses the
 * replacements it knows of; {@link #requireCreate(StackResource, JsonNode, boolean)} those a provisioner finds.
 */
public record ProvisionContext(CloudFormationTemplateEngine engine, String region,
                               String accountId, String stackName, String priorPhysicalId,
                               Consumer<StackEvent> progress, JsonNode priorProperties,
                               PropertyChanges changes, String delegatedRoleBoundaryArn,
                               CloudFormationTemplateEngine priorEngine, JsonNode updatePolicy,
                               JsonNode priorUpdatePolicy, CfnPassedRoles passedRoles,
                               CfnHandlerWork handlerWork, String updateReplacePolicy, boolean refusesReplacement) {

    public ProvisionContext {
        if (priorEngine == null) {
            priorEngine = engine;
        }
    }

    /** The context of an operation that may replace the resource. */
    public ProvisionContext(CloudFormationTemplateEngine engine, String region,
                            String accountId, String stackName, String priorPhysicalId,
                            Consumer<StackEvent> progress, JsonNode priorProperties,
                            PropertyChanges changes, String delegatedRoleBoundaryArn,
                            CloudFormationTemplateEngine priorEngine, JsonNode updatePolicy,
                            JsonNode priorUpdatePolicy, CfnPassedRoles passedRoles,
                            CfnHandlerWork handlerWork, String updateReplacePolicy) {
        this(engine, region, accountId, stackName, priorPhysicalId, progress, priorProperties, changes,
                delegatedRoleBoundaryArn, priorEngine, updatePolicy, priorUpdatePolicy, passedRoles, handlerWork,
                updateReplacePolicy, false);
    }

    /** The context for a resource whose template gives no {@code UpdateReplacePolicy}. */
    public ProvisionContext(CloudFormationTemplateEngine engine, String region,
                            String accountId, String stackName, String priorPhysicalId,
                            Consumer<StackEvent> progress, JsonNode priorProperties,
                            PropertyChanges changes, String delegatedRoleBoundaryArn,
                            CloudFormationTemplateEngine priorEngine, JsonNode updatePolicy,
                            JsonNode priorUpdatePolicy, CfnPassedRoles passedRoles,
                            CfnHandlerWork handlerWork) {
        this(engine, region, accountId, stackName, priorPhysicalId, progress, priorProperties, changes,
                delegatedRoleBoundaryArn, priorEngine, updatePolicy, priorUpdatePolicy, passedRoles, handlerWork,
                null);
    }

    /** The context without a check of what the resource needs, which the dispatcher's own always has. */
    public ProvisionContext(CloudFormationTemplateEngine engine, String region,
                            String accountId, String stackName, String priorPhysicalId,
                            Consumer<StackEvent> progress, JsonNode priorProperties,
                            PropertyChanges changes, String delegatedRoleBoundaryArn,
                            CloudFormationTemplateEngine priorEngine, JsonNode updatePolicy,
                            JsonNode priorUpdatePolicy) {
        this(engine, region, accountId, stackName, priorPhysicalId, progress, priorProperties, changes,
                delegatedRoleBoundaryArn, priorEngine, updatePolicy, priorUpdatePolicy, null, null);
    }

    /** The context without update policies, as used by existing provisioners. */
    public ProvisionContext(CloudFormationTemplateEngine engine, String region,
                            String accountId, String stackName, String priorPhysicalId,
                            Consumer<StackEvent> progress, JsonNode priorProperties,
                            PropertyChanges changes, String delegatedRoleBoundaryArn,
                            CloudFormationTemplateEngine priorEngine) {
        this(engine, region, accountId, stackName, priorPhysicalId, progress, priorProperties, changes,
                delegatedRoleBoundaryArn, priorEngine, null, null);
    }

    /** Update policies without an explicit change list or previous deployment engine. */
    public ProvisionContext(CloudFormationTemplateEngine engine, String region,
                            String accountId, String stackName, String priorPhysicalId,
                            Consumer<StackEvent> progress, JsonNode priorProperties,
                            JsonNode updatePolicy, JsonNode priorUpdatePolicy) {
        this(engine, region, accountId, stackName, priorPhysicalId, progress, priorProperties, null,
                null, null, updatePolicy, priorUpdatePolicy);
    }

    /** The context without the previous deployment's engine; see the record's description. */
    public ProvisionContext(CloudFormationTemplateEngine engine, String region,
                            String accountId, String stackName, String priorPhysicalId,
                            Consumer<StackEvent> progress, JsonNode priorProperties,
                            PropertyChanges changes, String delegatedRoleBoundaryArn) {
        this(engine, region, accountId, stackName, priorPhysicalId, progress, priorProperties, changes,
                delegatedRoleBoundaryArn, null, null, null);
    }

    /**
     * The context as every provisioner but the IAM role one needs it: no delegation cap, which is
     * what a stack created by any ordinary caller carries.
     */
    public ProvisionContext(CloudFormationTemplateEngine engine, String region,
                            String accountId, String stackName, String priorPhysicalId,
                            Consumer<StackEvent> progress, JsonNode priorProperties,
                            PropertyChanges changes) {
        this(engine, region, accountId, stackName, priorPhysicalId, progress, priorProperties, changes, null);
    }

    public boolean retainFailedResources() {
        return engine != null && engine.retainFailedResources();
    }

    /**
     * Requires {@code iam:PassRole} for the roles {@code resource} is given ({@link CfnPassedRoles}): those
     * {@code requests} name, as its service needs it of the same requests made directly. It is called once for a
     * resource, with all of them, before anything changes: by the dispatcher for the types {@link CfnRoleRequests}
     * reads, and by the provisioner of any other.
     */
    void passRoles(StackResource resource, JsonNode props, List<RoleRequest> requests) {
        if (!checksPassedRoles()) {
            return;
        }
        passedRoles.require(resource, writes(resource.getResourceType(), props), requests, region);
    }

    /** As above for a resource that is changed where it is, which has the roles {@code held} pass already. */
    void passOtherRoles(StackResource resource, List<RoleRequest> held, List<RoleRequest> requests) {
        if (checksPassedRoles()) {
            passedRoles.requireOthers(resource, held, requests, region);
        }
    }

    /** Whether the resource is created or one of its properties changed, so CloudFormation makes a call for it. */
    boolean writes(String resourceType, JsonNode props) {
        return !isUpdate() || !changes(resourceType, props).written().isEmpty();
    }

    /**
     * Whether the update is known to leave the properties {@code names} as they were. CloudFormation changes only what
     * the template changed, so what was changed outside the stack stays.
     */
    boolean leaves(String resourceType, JsonNode props, String... names) {
        PropertyChanges known = changes(resourceType, props);
        return leavesUnchanged(known) && Collections.disjoint(known.written(), List.of(names));
    }

    /** The {@code props} without those that the update leaves, for one that changes the resource where it is. */
    JsonNode written(String resourceType, JsonNode props) {
        return written(resourceType, props, props);
    }

    /** As above, of the {@code values} that {@code props} were read as. */
    JsonNode written(String resourceType, JsonNode props, JsonNode values) {
        PropertyChanges known = changes(resourceType, props);
        if (values == null || !values.isObject() || !leavesUnchanged(known)) {
            return values;
        }
        ObjectNode written = JsonNodeFactory.instance.objectNode();
        Set<String> names = known.written();
        values.properties().stream().filter(property -> names.contains(property.getKey()))
                .forEach(property -> written.set(property.getKey(), property.getValue()));
        return written;
    }

    /** Whether the update is known to change the properties {@code names} alone, or nothing. */
    boolean leavesAllBut(String resourceType, JsonNode props, String... names) {
        PropertyChanges known = changes(resourceType, props);
        return leavesUnchanged(known) && Set.of(names).containsAll(known.written());
    }

    /** Whether the update is known to leave the tags of {@code resource}, which it changes where it is. */
    boolean leavesTags(StackResource resource) {
        String holder = tagHolder(resource);
        return holder != null && !changes.written().contains(holder);
    }

    /**
     * Those of the tags {@code wanted}, which the template has, that the update gives {@code resource}: none where it
     * only takes others away. It was asked for no right to give one then, so it leaves a tag that was changed outside
     * the stack as it is.
     */
    Map<String, String> givenTags(StackResource resource, Map<String, String> wanted) {
        return onlyTakesTags(resource) ? Map.of() : wanted;
    }

    /** Whether the update is known to take tags of {@code resource} away and to give it none. */
    boolean onlyTakesTags(StackResource resource) {
        return handlerWork != null && handlerWork.onlyTakesTags() && tagHolder(resource) != null;
    }

    /** Whether the update is known to change the tags of {@code resource} and nothing else. */
    boolean changesTagsAlone(StackResource resource) {
        String holder = tagHolder(resource);
        return holder != null && changes.written().equals(Set.of(holder));
    }

    /** The property that holds the tags of {@code resource}, or null when the engine did not say what changes. */
    private String tagHolder(StackResource resource) {
        if (changes == null || !leavesUnchanged(changes) || !priorPhysicalId.equals(resource.getPhysicalId())) {
            return null;
        }
        String pointer = CfnHandlerRequests.tagPointer(resource.getResourceType());
        return pointer == null ? null : pointer.split("/")[1];
    }

    /**
     * False too for an update that replaces the resource, whose replacement needs every setting, and for one that
     * finishes what a failed create, or a failed rollback, left half done.
     */
    private boolean leavesUnchanged(PropertyChanges known) {
        return isUpdate() && priorProperties != null && !known.requiresReplacement()
                && !writesAll();
    }

    /**
     * Whether the update writes every property, as a create or an update that failed may have left any of them
     * otherwise. {@link #changes} may then call each of them changed.
     */
    boolean writesAll() {
        return handlerWork != null && handlerWork.writesAll();
    }

    /**
     * Whether what an earlier update recorded to be undone from is still to be used ({@link #finishUndo}). It is not
     * where that update succeeded and its rollback was skipped: what it gave stays until an update changes it.
     */
    boolean owesUndo() {
        return handlerWork == null || handlerWork.writesAll();
    }

    /**
     * The names of what the update adds, changes or drops. Where it {@link #writesAll writes every property}, a change
     * is only one that gives the property another value than the previous template did, as {@link #replacementEngine}
     * has it.
     */
    List<String> valueChanges(String resourceType, JsonNode props) {
        return changes(resourceType, props).byName().values().stream()
                .filter(change -> change.kind() != PropertyChanges.Kind.UNCHANGED)
                .filter(change -> !writesAll() || change.prior() == null || change.current() == null
                        || !value(change.prior(), replacementEngine()).equals(value(change.current(), engine)))
                .map(PropertyChanges.PropertyChange::name).toList();
    }

    /**
     * Requires what a request the provisioner is about to make needs, where the check of the resource's handler takes
     * any one of several actions ({@link CfnHandlerWork}): before it writes anything.
     */
    void requireCall(StackResource resource, String operation, JsonNode body) {
        if (handlerWork != null) {
            handlerWork.requireCall(resource, operation, body, this);
        }
    }

    /**
     * Requires what creating the resource needs, right before the provisioner makes it: an update makes one that is
     * gone, or that the engine has it replace. One it finds itself that it has to replace goes through
     * {@link #requireCreate(StackResource, JsonNode, boolean)}.
     */
    void requireCreate(StackResource resource, JsonNode props) {
        if (handlerWork != null && isUpdate()) {
            handlerWork.requireCreate(resource, props, this);
        }
    }

    /**
     * The same for a provisioner that compares what the resource has by now with what it is to have. Where the
     * operation may not replace a resource, a new one that takes the place of one that is {@code standing} is refused
     * as the engine refuses it, before anything is made or changed.
     *
     * @param standing whether the resource still has the entity that the new one takes the place of
     */
    void requireCreate(StackResource resource, JsonNode props, boolean standing) {
        requireReplacement(resource, standing);
        requireCreate(resource, props);
    }

    /** The part of {@link #requireCreate(StackResource, JsonNode, boolean)} that asks for no permission. */
    void requireReplacement(StackResource resource, boolean standing) {
        if (refusesReplacement && standing && isUpdate()) {
            resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
            throw CfnExceptions.replacementRefused();
        }
    }

    /**
     * Requires what creating the resource from {@code props} needs, where the provisioner makes more of the template's
     * properties than they were asked for as: right before it is made, on a create as on an update.
     */
    void requireCreateAs(StackResource resource, JsonNode props) {
        if (handlerWork != null) {
            handlerWork.requireCreateAs(resource, props, this);
        }
    }

    /**
     * Requires what the Query {@code request} for {@code operation} needs that creates the resource, for a provisioner
     * that knows all of it: right before it is made, on a create as on an update.
     */
    void requireCreateRequest(String operation, SentRequest request) {
        if (handlerWork != null) {
            handlerWork.requireCreateRequest(operation, request, this);
        }
    }

    /** Requires what writing the resource whole over {@code held} needs ({@link CfnHandlerWork#requireOverwrite}). */
    void requireOverwrite(StackResource resource, JsonNode props, ObjectNode held) {
        if (handlerWork != null && isUpdate()) {
            handlerWork.requireOverwrite(resource, props, held, this);
        }
    }

    /**
     * Requires what importing {@code definition} needs by what it makes, and gives whether it is another one than the
     * last ({@link CfnHandlerWork#requireImport}), which it counts as where that is not known.
     */
    boolean requireImport(StackResource resource, List<Needed> requests, ObjectNode definition,
                          Map<String, String> held) {
        return handlerWork == null || handlerWork.requireImport(resource, requests, definition, held, this);
    }

    /** Requires what changing the resource needs, for a create that then changes what it made. */
    void requireUpdate(StackResource resource, JsonNode props) {
        if (handlerWork != null) {
            handlerWork.requireUpdate(resource, props, this);
        }
    }

    /**
     * As {@link #requireCall}, for a request only the update makes: the rollback that undoes it makes no such
     * request, so it is not asked for again then.
     */
    void requireUpdateCall(StackResource resource, String operation, JsonNode body) {
        if (handlerWork != null) {
            handlerWork.requireCall(resource, operation, body, this, false);
        }
    }

    /** As {@link #requireUpdateCall}, for a request made in {@code region}, which need not be the stack's. */
    void requireUpdateCallIn(String region, String operation, JsonNode body) {
        if (handlerWork != null) {
            handlerWork.requireCallIn(region, operation, body);
        }
    }

    /**
     * Has the rollback ask for the request {@code operation} that undoes one of {@link #requireUpdateCall}: one that
     * takes something away names what is gone by then, so asking for that again would check it on nothing.
     */
    void undoneBy(StackResource resource, String operation, JsonNode body) {
        if (handlerWork != null) {
            handlerWork.undoneBy(resource, operation, body, this);
        }
    }

    /**
     * Requires the request {@code operation} that gives the resource entries of a list or takes some, and has the
     * rollback ask for {@code undo}. The templates do not tell of an entry that both have and the resource lost, or of
     * one it got, outside the stack or in an update whose rollback was skipped, so the provisioner says what it is
     * about to move.
     */
    void requireMove(StackResource resource, String operation, String undo, JsonNode body) {
        requireUpdateCall(resource, operation, body);
        undoneBy(resource, undo, body);
    }

    /**
     * As {@link #requireMove}, for actions that the service asks its caller for beside its own and that are no requests
     * ({@link CfnHandlerWork#requireAllowedMove}).
     */
    void requireAllowedMove(StackResource resource, String action, String undo) {
        if (handlerWork != null) {
            handlerWork.requireAllowedMove(resource, action, undo, this);
        }
    }

    /** Requires what bringing the entries of a list from {@code held} to {@code wanted} takes, each way as above. */
    void requireMoves(StackResource resource, Collection<?> held, Collection<?> wanted, String gives, String takes,
                      JsonNode body) {
        if (!held.containsAll(wanted)) {
            requireMove(resource, gives, takes, body);
        }
        if (!wanted.containsAll(held)) {
            requireMove(resource, takes, gives, body);
        }
    }

    /** The same of a request made in {@code region}, which need not be the stack's. */
    void undoneByIn(String region, StackResource resource, String operation, JsonNode body) {
        if (handlerWork != null) {
            handlerWork.undoneByIn(region, resource, operation, body, this);
        }
    }

    /** The same of a request that {@link #requireImport} asks for. */
    void undoneBy(StackResource resource, Needed request, JsonNode body) {
        if (handlerWork != null) {
            handlerWork.undoneBy(resource, request, body, this);
        }
    }

    /**
     * Whether a provisioner may undo its own update after a step of it failed ({@link CfnHandlerWork#mayUndo}): asked
     * before it writes anything. Where it may not, it leaves the resource and the snapshot of the update as they are.
     */
    boolean mayUndo(StackResource resource) {
        return handlerWork == null || handlerWork.mayUndo(resource, region);
    }

    /**
     * Notes whether what this update changed of a resource where it is {@code stands}: it is done, and what fails from
     * now on leaves it to the rollback of the stack, or the provisioner has undone it.
     */
    void noteChange(boolean stands) {
        if (handlerWork != null) {
            handlerWork.noteChange(stands);
        }
    }

    /** Has the rollback of this update ask for a delete of {@code resource}, which it made. */
    void undoneByDelete(StackResource resource) {
        if (handlerWork != null) {
            handlerWork.undoneByDelete(resource);
        }
    }

    /** What is known of {@code physicalId}, which this provision made ({@link CfnHandlerWork#known}). */
    Map<String, String> knownOf(StackResource resource, String physicalId) {
        return handlerWork == null ? Map.of() : handlerWork.known(resource, physicalId, this);
    }

    /** Why this provision may not delete {@code physicalId} again, which it made, or empty when it may. */
    Optional<String> removalRefusal(StackResource resource, String physicalId, Map<String, String> known) {
        return handlerWork == null ? Optional.empty()
                : handlerWork.removalRefusal(resource, physicalId, known, region);
    }

    /** The undo record {@code key} this update began, or null ({@link CfnHandlerWork#recorded}). */
    String recorded(StackResource resource, String key) {
        return handlerWork == null ? resource.getAttributes().get(key) : handlerWork.recorded(resource, key);
    }

    /**
     * Runs {@code undo}, with which a provisioner finishes the rollback of an earlier update before it goes on with
     * this one, once what that takes is required ({@link CfnHandlerWork#finishUndo}).
     */
    void finishUndo(StackResource resource, Runnable undo) {
        if (handlerWork == null) {
            undo.run();
        } else {
            handlerWork.finishUndo(resource, region, undo);
        }
    }

    /** Requires what taking away tags given outside the stack needs, for an update that does. */
    void requireUntag(StackResource resource) {
        if (handlerWork != null && isUpdate()) {
            handlerWork.requireUntag(resource, this);
        }
    }

    /** Requires what giving back tags that were changed outside the stack needs, for an update that does. */
    void requireTag(StackResource resource) {
        if (handlerWork != null && isUpdate()) {
            handlerWork.requireTag(resource, this);
        }
    }

    /** Requires what an update needs whose type has no action for one ({@link CfnHandlerWork#requireRemake}). */
    void requireRemake(StackResource resource, JsonNode props, boolean deletes) {
        if (handlerWork != null && isUpdate()) {
            handlerWork.requireRemake(resource, props, deletes, this);
        }
    }

    /** Requires what deleting the resource an update replaces needs, for a provisioner that does so itself. */
    void requireDelete(StackResource resource) {
        if (handlerWork != null && isUpdate()) {
            handlerWork.requireDelete(resource, this);
        }
    }

    /**
     * Whether a rollback puts the resource back on its previous properties through this provision. What the
     * resource records of its last provision then describes the attempted properties, not the ones put back, and
     * the values the update is told apart by (the other template's, or the recorded ones) cannot be relied on.
     */
    boolean restoresPrevious() {
        return passedRoles != null && passedRoles.restores();
    }

    /**
     * Whether the resource gets values it had before: from a rollback's own provision, or because the stack goes back
     * to its last stable state. They are taken as they were, also where a new request with them is refused today.
     * For checks of a value's form alone: going back to a stable state can bring values of now, such as a nested
     * stack's template or a secret, so only {@link #restoresPrevious} may spare the caller a right.
     */
    boolean takesFormerValues() {
        return restoresPrevious() || (changes != null && changes.goesBack());
    }

    /** Whether {@link #passRoles} decides anything. */
    boolean checksPassedRoles() {
        return passedRoles != null && passedRoles.enforced();
    }

    /** Authenticated caller or validated execution role, available only during this operation. */
    public Optional<ExecutionIdentity> executionIdentity() {
        return CloudFormationExecutionScope.current();
    }

    public ProvisionContext(CloudFormationTemplateEngine engine, String region,
                            String accountId, String stackName, String priorPhysicalId,
                            Consumer<StackEvent> progress, JsonNode priorProperties) {
        this(engine, region, accountId, stackName, priorPhysicalId, progress, priorProperties, null);
    }

    public ProvisionContext(CloudFormationTemplateEngine engine, String region,
                            String accountId, String stackName, String priorPhysicalId) {
        this(engine, region, accountId, stackName, priorPhysicalId, event -> {}, null, null);
    }

    /**
     * A copy of this context that differs only in the prior physical id. The engine's change list,
     * the previous properties and the progress callback travel with it, so a provisioner that
     * re-bases its context (after restoring a rollback snapshot, or for a cleanup record) does not
     * drop the engine's statement of the update, and a component added later is kept too.
     */
    public ProvisionContext withPriorPhysicalId(String priorPhysicalId) {
        return new ProvisionContext(engine, region, accountId, stackName, priorPhysicalId, progress,
                priorProperties, changes, delegatedRoleBoundaryArn, priorEngine, updatePolicy, priorUpdatePolicy,
                passedRoles, handlerWork, updateReplacePolicy, refusesReplacement);
    }

    /** A copy of this context that differs only in the previous properties, which its prior engine resolves. */
    ProvisionContext withPriorProperties(JsonNode priorProperties) {
        return new ProvisionContext(engine, region, accountId, stackName, priorPhysicalId, progress,
                priorProperties, changes, delegatedRoleBoundaryArn, priorEngine, updatePolicy, priorUpdatePolicy,
                passedRoles, handlerWork, updateReplacePolicy, refusesReplacement);
    }

    /**
     * The update to {@code props} the other way round, as its rollback makes it: from {@code props} to the previous
     * properties, which its {@link #engine} resolves as the previous deployment did ({@link #deployedEngine}).
     */
    ProvisionContext reversed(JsonNode props) {
        return new ProvisionContext(deployedEngine(), region, accountId, stackName, priorPhysicalId, progress, props,
                null, delegatedRoleBoundaryArn, engine);
    }

    /**
     * The engine for a previous property that the update cannot change on the resource that is there, where the
     * provisioner decides itself whether it replaces the resource, or refuses the change
     * ({@link CloudFormationTemplateEngine#forReplacement}).
     */
    CloudFormationTemplateEngine replacementEngine() {
        return CloudFormationTemplateEngine.forReplacement(priorEngine, engine);
    }

    /**
     * The engine for a previous property that the rollback of this update puts back, with what its references to
     * Parameter Store had in the previous deployment, where the stack kept that. An update has it as its
     * {@link #priorEngine} already, except the one RollbackStack makes, whose prior engine reads the parameters.
     */
    CloudFormationTemplateEngine deployedEngine() {
        CloudFormationTemplateEngine deployed = priorEngine.deployed();
        return deployed == null ? priorEngine : deployed;
    }

    /**
     * A copy of this context for a resource that is provisioned as one of {@code resourceType}, which its previous
     * template gives {@code priorProperties} and this one {@code properties}. What the update changes is what differs
     * between the values of those. The engine alone knows that an export or a dynamic reference moved under the same
     * text, and says so of the resource's own properties: one that {@code properties} has as it is there is as it says,
     * and any other that reads such a value then counts as changed.
     */
    ProvisionContext as(String resourceType, JsonNode priorProperties, JsonNode properties) {
        PropertyChanges own = PropertyChanges.between(resourceType, isUpdate(), priorProperties, properties,
                values(priorProperties, priorEngine), values(properties, engine));
        if (changes != null && changes.byName().values().stream().anyMatch(change ->
                change.kind() == PropertyChanges.Kind.CHANGED && Objects.equals(change.prior(), change.current()))) {
            own = own.withMoved(change -> !statesUnchanged(change) && readsLookup(change.current()));
        }
        return new ProvisionContext(engine, region, accountId, stackName, priorPhysicalId, progress,
                priorProperties, own, delegatedRoleBoundaryArn, priorEngine, updatePolicy, priorUpdatePolicy,
                passedRoles, handlerWork, updateReplacePolicy, refusesReplacement);
    }

    private boolean statesUnchanged(PropertyChanges.PropertyChange change) {
        PropertyChanges.PropertyChange stated = changes.byName().get(change.name());
        return stated != null && stated.kind() == PropertyChanges.Kind.UNCHANGED
                && Objects.equals(stated.current(), change.current());
    }

    /** False for a value that cannot be resolved, which the provisioner fails on. */
    private boolean readsLookup(JsonNode property) {
        try {
            return CfnResolvedChanges.readsLookup(property, engine);
        } catch (RuntimeException unresolved) {
            return false;
        }
    }

    /** What the previous template gave the resource, or null when that is not known. */
    ObjectNode priorValues() {
        return values(priorProperties, priorEngine);
    }

    private static ObjectNode values(JsonNode properties, CloudFormationTemplateEngine engine) {
        if (properties == null || !properties.isObject()) {
            return null;
        }
        ObjectNode values = JsonNodeFactory.instance.objectNode();
        properties.properties().forEach(property ->
                values.set(property.getKey(), value(property.getValue(), engine)));
        return values;
    }

    /** What {@code property} resolves to; one that cannot be resolved is compared as it is written. */
    private static JsonNode value(JsonNode property, CloudFormationTemplateEngine engine) {
        try {
            return engine.resolveNodeOmittingNoValue(property);
        } catch (RuntimeException unresolved) {
            return property;
        }
    }

    /** Intermediate resource events retain the stack pipeline's event IDs and metadata. */
    public static void report(Consumer<StackEvent> progress, String physicalId, String status, String reason) {
        StackEvent event = new StackEvent();
        event.setPhysicalResourceId(physicalId);
        event.setResourceStatus(status);
        event.setResourceStatusReason(reason);
        progress.accept(event);
    }

    /** A context for a first-time create, with no prior physical id. */
    public ProvisionContext(CloudFormationTemplateEngine engine, String region,
                            String accountId, String stackName) {
        this(engine, region, accountId, stackName, null);
    }

    /**
     * Whether this logical resource already had a physical id from an earlier successful provision,
     * i.e. {@code provision} is running as the update path rather than the create path.
     *
     * <p>Captured when the context is built rather than read from the {@code StackResource},
     * because {@code provision} assigns the new physical id onto that resource as it works: a
     * resource-derived check flips from false to true mid-method and silently changes meaning.
     *
     * <p>Two things this does not mean. It is not "the stack is being updated" (a resource added by
     * an UpdateStack reads false, correctly). And it is not "AWS would update rather than replace"
     * — a replacing update still arrives here with the old physical id, so a provisioner treating
     * this as "reuse the existing entity" must still reject or replace on createOnly properties.
     */
    public boolean isUpdate() {
        return isUpdate(priorPhysicalId);
    }

    /**
     * The one definition of "this call is an update": a non-blank prior physical id. The engine
     * uses it to build the property changes it hands a provisioner, so the statement and
     * {@link #isUpdate()} cannot disagree.
     */
    public static boolean isUpdate(String priorPhysicalId) {
        return priorPhysicalId != null && !priorPhysicalId.isBlank();
    }

    /**
     * Whether the previous template declared {@code name} on this resource, which tells an update
     * that removes a property apart from one the stack never declared.
     *
     * <p>Reads the previous template's properties after its conditions chose each top-level
     * {@code Fn::If}, so one that chose {@code AWS::NoValue} was not declared. False for a resource
     * that was never provisioned, which has no prior physical id: a create, a resource the previous
     * template did not have, and one whose {@code Condition} kept it out.
     */
    public boolean previouslyDeclared(String name) {
        return isUpdate() && priorProperties != null && priorProperties.has(name)
                && !priorProperties.get(name).isNull();
    }

    /** Legacy view of properties removed from the declared template. */
    public Set<String> droppedProperties(JsonNode props) {
        return PropertyChanges.between(null, isUpdate(), priorProperties, props).dropped();
    }

    /**
     * What this update did to each top-level property of the resource: the engine's own statement
     * when it made one, which decides changed against unchanged by the forms CloudFormation
     * compares, otherwise one derived from this context's previous properties and {@code props}.
     * {@code resourceType} only tells which properties are create-only on the derived form.
     *
     * <p>{@code changes(...).dropped()} is the set an update that removes a property has to clear:
     * the properties the previous template declared and {@code props} no longer has. A property the
     * stack never declared is not in it, so a value set outside the stack survives, and a property
     * whose {@code Fn::If} chose {@code AWS::NoValue} on either template counts as not declared
     * there, as in {@link #previouslyDeclared}. It is empty for a create, and for a resource whose
     * previous template did not declare it.
     *
     * <p>The rule only says which names went; what clearing one means is the service's own. A
     * provisioner clears each by the call its service offers and leaves out the ones AWS keeps
     * (a create-only property is a replacement question, not a clear).
     */
    public PropertyChanges changes(String resourceType, JsonNode props) {
        if (changes != null) {
            return changes;
        }
        return PropertyChanges.between(resourceType, isUpdate(), priorProperties, props);
    }

    /**
     * The physical name and whether the update replaces, from the engine's change: a replacing
     * update that names nothing gets a fresh generated name rather than the prior one, and a
     * replacing update whose name, after {@code normalizeName}, is still the prior id is refused,
     * since AWS cannot replace a custom-named resource under the same name. An overload of
     * {@link #changes(String, JsonNode)}, so the ratchet in {@code CfnSchemaCoverageTest} sees the call.
     */
    NamedChange changes(String resourceType, JsonNode props, String explicitName, String logicalId,
                        int maxLength, boolean lowercase, UnaryOperator<String> normalizeName) {
        return changes(resourceType, props, explicitName, logicalId, maxLength, lowercase, normalizeName, false);
    }

    NamedChange changes(String resourceType, JsonNode props, String explicitName, String logicalId,
                        int maxLength, boolean lowercase, UnaryOperator<String> normalizeName, boolean priorIsStub) {
        return changes(resourceType, props, explicitName,
                () -> generatePhysicalName(stackName, logicalId, maxLength, lowercase), normalizeName, priorIsStub);
    }

    /** Uses the supplied generator for a resource type whose generated name has its own AWS format. */
    NamedChange changes(String resourceType, JsonNode props, String explicitName, Supplier<String> generatedName,
                        UnaryOperator<String> normalizeName, boolean priorIsStub) {
        boolean decided = isUpdate() && changes(resourceType, props).requiresReplacement();
        boolean generates = (explicitName == null || explicitName.isBlank())
                && (decided || priorIsStub || !isUpdate());
        String name = normalizeName.apply(generates ? generatedName.get()
                : stablePhysicalName(explicitName, generatedName));
        if (generates) {
            requireNamed(name);
        }
        if (decided && reusesPriorEntity(name)) {
            throw CfnExceptions.customNamedReplacement(name);
        }
        // A name that resolves away from the prior id is a new entity even where the change could not
        // see it (a moved dynamic reference whose digest is gone), so the prior one is still cleaned up.
        return new NamedChange(name, decided || (isUpdate() && !reusesPriorEntity(name)));
    }

    record NamedChange(String name, boolean replaces) { }

    /**
     * Resolves a CloudFormation tag property to a map, preserving template order. Both registry
     * shapes are read: the {@code [{Key, Value}]} list most types declare, and the
     * {@code {key: value}} object types such as {@code AWS::Batch::*} declare. The whole node is
     * resolved first so an {@code Fn::If} wrapping it works, not just intrinsics inside each entry.
     * Entries whose key resolves blank are skipped and a missing value becomes {@code ""}; an
     * absent property, or one of any other shape, yields an empty map, never null.
     *
     * <p>Deliberately does not validate. Callers needing AWS's tag rules (the 50-tag cap, the
     * reserved {@code aws:} prefix) keep their own validating parse, and callers using null to mean
     * "the template said nothing, leave stored tags alone" must keep that distinction themselves.
     */
    public Map<String, String> resolveTags(JsonNode props, String name) {
        return resolveTags(props, name, engine);
    }

    public static Map<String, String> resolveTags(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (props == null || !props.has(name)) {
            return tags;
        }
        JsonNode resolved = engine.resolveNode(props.get(name));
        if (resolved == null) {
            return tags;
        }
        if (resolved.isObject()) {
            resolved.properties().iterator().forEachRemaining(entry -> {
                String value = engine.resolve(entry.getValue());
                tags.put(entry.getKey(), value == null ? "" : value);
            });
            return tags;
        }
        if (!resolved.isArray()) {
            return tags;
        }
        for (JsonNode tag : resolved) {
            String key = engine.resolve(tag.path("Key"));
            if (key == null || key.isBlank()) {
                continue;
            }
            String value = engine.resolve(tag.path("Value"));
            tags.put(key, value == null ? "" : value);
        }
        return tags;
    }

    /**
     * The tags CloudFormation gives the resource itself: "In addition to any tags you define, CloudFormation
     * automatically creates the following stack-level tags with the aws: prefix". A resource that Cloud Control
     * makes is in no stack, so it has none.
     */
    public Map<String, String> stackOwnTags(StackResource resource) {
        String stackId = engine.stackId();
        return !AwsArnUtils.isArn(stackId) ? Map.of() : Map.of("aws:cloudformation:stack-name", stackName,
                "aws:cloudformation:stack-id", stackId, "aws:cloudformation:logical-id", resource.getLogicalId());
    }

    /** Resolves an optional property through the engine, or null when absent/explicitly null. */
    public String resolveOptional(JsonNode props, String name) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        return engine.resolve(props.get(name));
    }

    /**
     * Resolves an optional property, or null when it is absent, explicitly null, or an intrinsic
     * resolves it to nothing: the engine resolves {@code AWS::NoValue} to blank, which is how the
     * common {@code Fn::If [cond, value, AWS::NoValue]} drops a property. A blank written into the
     * template is kept, for the caller to reject as AWS would. A {@code Ref} to a parameter whose
     * value is blank cannot be told apart from {@code AWS::NoValue} here, so it is null as well.
     */
    public String resolveOptionalWritten(JsonNode props, String name) {
        String value = resolveOptional(props, name);
        return value == null || (value.isBlank() && !props.get(name).isString()) ? null : value;
    }

    /**
     * Resolves an optional property that limits what a permission, role or user may do, or null where the template has
     * none, {@code AWS::NoValue} included. One that is there but empty, such as a {@code Ref} to a parameter without a
     * value, is refused: the resource would be made without the limit.
     */
    public String resolveOptionalLimit(JsonNode props, String name, String resourceType) {
        if (props == null || !props.has(name)) {
            return null;
        }
        JsonNode written = engine.omitNoValue(props.get(name));
        if (written != null && written.isMissingNode()) {
            return null;
        }
        String value = resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", resourceType + " " + name + " must not be empty.", 400);
        }
        return value;
    }

    /**
     * Resolves a property the resource type requires. One that is absent, or resolves blank, is a
     * ValidationError that names the type and the property.
     */
    public String resolveRequired(JsonNode props, String name, String resourceType) {
        String value = resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", resourceType + " requires " + name, 400);
        }
        return value;
    }

    /** The property resolved through the template, or null when it is absent, null or {@code AWS::NoValue}. */
    public JsonNode resolvedProperty(JsonNode props, String name) {
        if (props == null || !props.hasNonNull(name)) {
            return null;
        }
        JsonNode resolved = engine.resolveNodeOmittingNoValue(props.get(name));
        return resolved == null || resolved.isMissingNode() || resolved.isNull() ? null : resolved;
    }

    /**
     * Resolves a map-of-strings property in template order, or null when it is absent or resolves to
     * {@code AWS::NoValue}. A member that resolves to {@code AWS::NoValue} is left out, as
     * CloudFormation leaves it out. A property that is not an object, or a member that is not a
     * scalar, is a ValidationError that names the type and the property.
     */
    public Map<String, String> resolveStringMap(JsonNode props, String name, String resourceType) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        JsonNode resolved = engine.resolveNodeOmittingNoValue(props.get(name));
        if (resolved != null && resolved.isMissingNode()) {
            return null;
        }
        if (resolved == null || !resolved.isObject()) {
            throw notAStringMap(name, resourceType);
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> member : resolved.properties()) {
            if (!member.getValue().isValueNode() || member.getValue().isNull()) {
                throw notAStringMap(name, resourceType);
            }
            values.put(member.getKey(), JsonNodes.asText(member.getValue()));
        }
        return values;
    }

    private static AwsException notAStringMap(String name, String resourceType) {
        return new AwsException("ValidationError", resourceType + " " + name + " must be a map of strings", 400);
    }

    /**
     * Resolves an optional integer property, or null where {@link #resolveOptionalWritten} is. A value
     * written into the template has to be an integer, a literal blank included, as CloudFormation's
     * schema type check requires.
     */
    public Integer resolveOptionalInt(JsonNode props, String name) {
        String value = resolveOptionalWritten(props, name);
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw notAnInteger(name);
        }
    }

    /**
     * Like {@link #resolveOptionalInt}, for an integer of any size: a value beyond an {@code int} is
     * the service's to answer, not the reader's. What counts as absent and the refusal of a value that
     * is no integer are the same.
     */
    public BigInteger resolveOptionalBigInteger(JsonNode props, String name) {
        String value = resolveOptionalWritten(props, name);
        if (value == null) {
            return null;
        }
        if (!QueryConstraintCheck.isInteger(value)) {
            throw notAnInteger(name);
        }
        return new BigInteger(value.trim());
    }

    private static AwsException notAnInteger(String name) {
        return new AwsException("ValidationError", "Value of property " + name + " must be an integer.", 400);
    }

    /**
     * Resolves an optional boolean property, or null when it is absent or explicitly null. An intrinsic
     * that resolves to empty ({@code AWS::NoValue}) stays null too. Any other value has to be true or
     * false in any case, the string forms CloudFormation also accepts included; anything else, a
     * whitespace-only intrinsic result included, is refused rather than read as false.
     */
    public Boolean resolveOptionalBoolean(JsonNode props, String name) {
        String value = resolveOptional(props, name);
        if (value == null || (value.isEmpty() && !props.get(name).isString())) {
            return null;
        }
        String trimmed = value.trim();
        if (!"true".equalsIgnoreCase(trimmed) && !"false".equalsIgnoreCase(trimmed)) {
            throw new AwsException("ValidationError", "Value of property " + name + " must be a boolean.", 400);
        }
        return Boolean.parseBoolean(trimmed);
    }

    /**
     * Resolves an optional property through the engine, falling back to {@code defaultValue} when it
     * is absent or resolves to blank. Shared by the per-service provisioners so none carries its own
     * copy.
     */
    public String resolveOrDefault(JsonNode props, String name, String defaultValue) {
        String value = resolveOptional(props, name);
        return (value != null && !value.isBlank()) ? value : defaultValue;
    }

    /**
     * Resolves a list property to its non-blank elements, or an empty list when absent.
     *
     * <p>Routes through {@code engine.resolveStringList} so a list-valued intrinsic
     * ({@code Fn::Split} / {@code Fn::GetAZs} / {@code Fn::Cidr}, including one selected by an
     * {@code Fn::If}) expands to its real values instead of collapsing to a single comma-joined
     * string — the shape CDK emits for cross-stack references (issue #2937). Kept in lockstep
     * with the monolith helper the per-service provisioners were split from.
     */
    public List<String> resolveStringList(JsonNode props, String name) {
        if (props == null || !props.has(name)) {
            return new ArrayList<>();
        }
        return new ArrayList<>(engine.resolveStringList(props.get(name)));
    }

    /**
     * The resolved {@code PolicyDocument} of an IAM policy resource as a JSON string, defaulting to
     * an empty policy when the property is absent. Shared by the IAM policy provisioners so neither
     * carries its own copy.
     */
    public String resolvePolicyDocument(JsonNode props) {
        JsonNode documentNode = props != null ? props.get("PolicyDocument") : null;
        String resolved = documentNode != null ? engine.resolveJsonAttributeStrict(documentNode) : null;
        return resolved != null ? resolved : "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    }

    /**
     * The physical name for a resource whose name is create-only: the template's name when it gives
     * one, otherwise the name this resource already had, and only failing both a freshly generated
     * one.
     *
     * <p>Keeping the prior name is the part that matters. {@code provision} runs again on every
     * {@code UpdateStack}, so generating unconditionally gives an unnamed resource a new random name
     * each time, creating a second resource and orphaning the first with its data. The schemas make
     * this explicit: for these types the name is a {@code createOnlyProperty}, so an unchanged
     * template must keep the same physical id.
     *
     * <p>Only for types whose physical id <em>is</em> the name. Where it is something derived, such
     * as an SNS topic's ARN, the prior name has to come from the stored attribute instead.
     */
    public String stablePhysicalName(String explicitName, String logicalId, int maxLength,
                                     boolean lowercase) {
        return stablePhysicalName(explicitName, () -> generatePhysicalName(logicalId, maxLength, lowercase));
    }

    private String stablePhysicalName(String explicitName, Supplier<String> generatedName) {
        if (explicitName != null && !explicitName.isBlank()) {
            return explicitName;
        }
        if (priorPhysicalId != null && !priorPhysicalId.isBlank()) {
            return priorPhysicalId;
        }
        return generatedName.get();
    }

    /**
     * Whether {@code name} identifies the entity this resource already had, so the provisioner must
     * update it rather than create it.
     *
     * <p>Deliberately not the same question as {@link #isUpdate()}. A <em>replacing</em> update also
     * arrives with a prior physical id, but the provisioner has derived a different name for it and
     * must create; treating that as an update would try to mutate a resource that does not exist.
     * Comparing the derived name against the prior id is what separates the two, and it is the
     * check a provisioner needs whenever its service rejects a duplicate name.
     *
     * <p>Pairs with {@link #stablePhysicalName}: that keeps the name steady across an update, and
     * this tells the caller what the steady name now implies. Without it, a stable name turns the
     * second UpdateStack into a duplicate-create against services that reject one.
     */
    public boolean reusesPriorEntity(String name) {
        return isUpdate() && priorPhysicalId.equals(name);
    }

    /**
     * Tag keys the stored resource carries that the template no longer declares, for the caller to
     * untag before applying the desired set. CloudFormation drives a resource's tags to the
     * template's desired state on update: a dropped key is untagged, and a template with no
     * {@code Tags} at all leaves the resource untagged. A service's tag call alone never removes
     * anything (ECR's TagResource, for one, documents that unspecified tags are left unchanged), so
     * the removal has to be computed here.
     *
     * <p>Iterates a copy, because some services hand back their live tag map and untagging while
     * walking it would modify the collection under iteration.
     */
    public static List<String> staleTagKeys(Map<String, String> current, Map<String, String> desired) {
        List<String> stale = new ArrayList<>();
        if (current == null) {
            return stale;
        }
        for (String key : List.copyOf(current.keySet())) {
            if (!desired.containsKey(key)) {
                stale.add(key);
            }
        }
        return stale;
    }

    /**
     * Whether {@code name} has the shape {@link #generatePhysicalName} gives this logical id: the
     * same prefix and length, ending in a 12-character lowercase hex suffix.
     */
    public boolean isGeneratedPhysicalName(String name, String logicalId, int maxLength, boolean lowercase) {
        return isGeneratedPhysicalName(name, stackName, logicalId, maxLength, lowercase);
    }

    /** {@link #isGeneratedPhysicalName(String, String, int, boolean)} for a resource of the stack {@code stackName}. */
    static boolean isGeneratedPhysicalName(String name, String stackName, String logicalId, int maxLength,
                                           boolean lowercase) {
        if (name == null || !name.matches("(.*-)?[0-9a-f]{12}")) {
            return false;
        }
        String sample = generatePhysicalName(stackName, logicalId, maxLength, lowercase);
        String prefix = name.substring(0, name.length() - 12);
        // A stack from before Floci shortened both parts has a name that lost only its end.
        String former = withoutItsEnd(lowercase ? stackName.toLowerCase() : stackName,
                lowercase ? logicalId.toLowerCase() : logicalId, maxLength);
        return prefix.equals(sample.substring(0, sample.length() - 12)) || prefix.equals(former);
    }

    /**
     * Generates a CloudFormation-style physical name: {@code <stack>-<logicalId>-<suffix>}. One that is too long loses
     * the end of the stack's name, of the logical id, or of both, so that a reader still recognizes each. That is how
     * AWS shortens names with limits from 24 to 100 characters. It documents no rule, and for longer limits no shortened
     * name is known, so those lose only the end of the whole.
     */
    public String generatePhysicalName(String logicalId, int maxLength, boolean lowercase) {
        return generatePhysicalName(logicalId, maxLength, lowercase, UnaryOperator.identity());
    }

    /**
     * The same for a type whose names are written another way than the generated one, which {@code written} gives.
     *
     * @throws AwsException {@code AccessDenied} when the resource may not be created under that name
     */
    String generatePhysicalName(String logicalId, int maxLength, boolean lowercase, UnaryOperator<String> written) {
        return requireNamed(written.apply(generatePhysicalName(stackName, logicalId, maxLength, lowercase)));
    }

    /**
     * {@code name}, which the resource gets because its template gives it none: every name that a provisioner
     * generates in a form of its own goes through here, for the create to be asked for under it.
     *
     * @throws AwsException {@code AccessDenied} when the resource may not be created under that name
     */
    String requireNamed(String name) {
        if (handlerWork != null) {
            handlerWork.requireNamed(name, this);
        }
        return name;
    }

    /** {@link #generatePhysicalName(String, int, boolean)} for a resource of the stack {@code stackName}. */
    static String generatePhysicalName(String stackName, String logicalId, int maxLength, boolean lowercase) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String stack = lowercase ? stackName.toLowerCase() : stackName;
        String resource = lowercase ? logicalId.toLowerCase() : logicalId;
        // The suffix stays whole, since a cut one would give distinct resources one name and break Ref and GetAtt.
        int room = maxLength - suffix.length() - 2;
        if (maxLength > 0 && stack.length() + resource.length() > room) {
            if (maxLength > 100) {
                return withoutItsEnd(stack, resource, maxLength) + suffix;
            }
            // Each part gets half of the room, and what one of them does not need goes to the other.
            int half = Math.max(0, room / 2);
            int forStack = Math.max(0, room - Math.min(resource.length(), half));
            int forResource = Math.max(0, room - Math.min(stack.length(), forStack));
            // AWS keeps a hyphen at the cut. Some services with lowercase names, such as RDS, refuse two in a row.
            stack = lowercase ? cut(stack, forStack) : stack.substring(0, Math.min(stack.length(), forStack));
            resource = cut(resource, forResource);
        }
        return Stream.of(stack, resource, suffix).filter(part -> !part.isEmpty()).collect(Collectors.joining("-"));
    }

    /** {@code <stack>-<logicalId>-} without its end where the suffix would not fit, and empty where nothing else fits. */
    private static String withoutItsEnd(String stack, String resource, int maxLength) {
        String kept = maxLength > 0 ? cut(stack + "-" + resource, Math.max(0, maxLength - 13)) : stack + "-" + resource;
        return kept.isEmpty() ? "" : kept + "-";
    }

    private static String cut(String part, int length) {
        String kept = part.length() > length ? part.substring(0, length) : part;
        while (kept.endsWith("-")) {
            kept = kept.substring(0, kept.length() - 1);
        }
        return kept;
    }
}
