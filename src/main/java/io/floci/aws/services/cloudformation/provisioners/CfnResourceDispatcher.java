package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.ChosenResourceId;
import io.floci.aws.core.common.ReservedTagKeys;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.services.cloudformation.CfnHandlerAccess;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions;
import io.floci.aws.services.cloudformation.CfnHandlerRefusals;
import io.floci.aws.services.cloudformation.CfnHandlerRequests;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Work;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.CfnRequestRefusedException;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnStackTags;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Routes each CloudFormation resource to the per-service provisioner that owns its type, through
 * {@link CloudFormationResourceRegistry}, and holds the two behaviours no provisioner owns: a type
 * nothing serves is stubbed (or refused, in strict mode), and a delete nothing serves is reported.
 * It also answers the engine's update-lifecycle questions (cleanup, rollback, replacement tracking)
 * by delegating to the owner, and offers Cloud Control its stack-less entry points.
 *
 * <p>No type-specific code belongs here. A new type gets a per-service provisioner; this class
 * only dispatches.
 */
@ApplicationScoped
public class CfnResourceDispatcher {

    private static final Logger LOG = Logger.getLogger(CfnResourceDispatcher.class);
    /** The stack and logical id a resource created with no enclosing stack is provisioned, and named, under. */
    private static final String STANDALONE_STACK = "cloudcontrol";
    private static final String STANDALONE_RESOURCE = "resource";

    /** The service segment of a stub's {@code Arn} attribute: the mark of a resource nothing was created for. */
    private static final String STUB_ARN_SERVICE = "stub";

    private final ObjectMapper objectMapper;
    private final CloudFormationResourceRegistry registry;
    private final CfnDynamicReferences dynamicReferences;
    private final EmulatorConfig config;
    private final CfnChosenIds chosenIds;
    private final CfnResourceAccess access;
    private final CfnHandlerAccess handlers;
    private final CfnEntityIdentities identities;

    public CfnResourceDispatcher(ObjectMapper objectMapper, CloudFormationResourceRegistry registry,
                                 CfnDynamicReferences dynamicReferences, EmulatorConfig config,
                                 CfnResourceAccess access) {
        this(objectMapper, registry, dynamicReferences, config, access, CfnEntityIdentities.none());
    }

    @Inject
    public CfnResourceDispatcher(ObjectMapper objectMapper, CloudFormationResourceRegistry registry,
                                 CfnDynamicReferences dynamicReferences, EmulatorConfig config,
                                 CfnResourceAccess access, CfnEntityIdentities identities) {
        this.objectMapper = objectMapper;
        this.registry = registry;
        this.dynamicReferences = dynamicReferences;
        this.config = config;
        this.chosenIds = new CfnChosenIds(config);
        this.access = Objects.requireNonNull(access, "access");
        this.handlers = new CfnHandlerAccess(access, resourceType -> registry.forType(resourceType)
                .map(owner -> owner.requiresItsRequests(resourceType)).orElse(false));
        this.identities = Objects.requireNonNull(identities, "identities");
    }

    /**
     * Whether the generic custom-resource handler serves a type, as the registry routes it; see
     * {@link CloudFormationResourceRegistry#isCustomResourceType}.
     */
    public boolean isCustomResourceType(String resourceType) {
        return registry.isCustomResourceType(resourceType);
    }

    /** Whether a provisioner serves {@code resourceType}, so a stack's resource of it is created and updated. */
    public boolean provisions(String resourceType) {
        return registry.forType(resourceType).isPresent();
    }

    public Map<String, CfnReplacement> conditionalReplacements(String resourceType, JsonNode priorProperties,
                                                               JsonNode properties) {
        return registry.forType(resourceType)
                .map(owner -> owner.conditionalReplacements(resourceType, priorProperties, properties)).orElse(Map.of());
    }

    public String referenceValue(String resourceType, String physicalId) {
        return registry.forType(resourceType).map(owner -> owner.referenceValue(physicalId)).orElse(physicalId);
    }

    /** Projects response IDs without changing the identity used by lifecycle operations. */
    public String publicPhysicalId(String resourceType, String physicalId) {
        if (physicalId == null) {
            return null;
        }
        return registry.forType(resourceType).map(owner -> owner.publicPhysicalId(physicalId)).orElse(physicalId);
    }

    /** Resolve an attribute using its resource owner's declared type. */
    public JsonNode attributeValue(String resourceType, String attributeName, String value) {
        return registry.forType(resourceType)
                .map(owner -> owner.attributeValue(resourceType, attributeName, value))
                .orElseGet(() -> objectMapper.getNodeFactory().textNode(value));
    }

    /**
     * {@link CfnResourceProvisioner#existing}, as far as the stack operation may create the resource: one that may not
     * is not told that the name is taken, and fails for the missing right when the resource is provisioned.
     */
    public Optional<String> existing(String resourceType, CfnKnownProperties known, JsonNode properties,
                                     CloudFormationTemplateEngine engine, String region) {
        return registry.forType(resourceType).flatMap(owner -> owner.existing(resourceType, known, region))
                .filter(taken -> mayCreate(resourceType, properties, engine, region));
    }

    private boolean mayCreate(String resourceType, JsonNode properties, CloudFormationTemplateEngine engine,
                              String region) {
        // Also for a type whose provisioner requires its requests itself, which it does only as it makes them.
        CfnHandlerAccess creates = new CfnHandlerAccess(access);
        if (!creates.enforces()) {
            return true;
        }
        if (!creates.asks(resourceType)) {
            return false;
        }
        try {
            creates.requireCreate(resourceType, properties, engine::resolveNode, engine.stackTagKeys(), region);
            return true;
        } catch (AwsException refused) {
            return false;
        }
    }

    public Set<String> importIdentifiers(String resourceType) {
        return registry.forType(resourceType).map(owner -> owner.importIdentifiers(resourceType)).orElse(Set.of());
    }

    public void importResource(StackResource resource, JsonNode properties, Map<String, String> identifiers,
                               ProvisionContext ctx) {
        CfnResourceProvisioner owner = registry.forType(resource.getResourceType()).orElseThrow(() ->
                new AwsException("ValidationError",
                        "Resource import is not supported for " + resource.getResourceType(), 400));
        owner.importResource(resource, properties, identifiers, ctx);
    }

    public Map<String, String> recoverMissingAttributes(StackResource resource, String region, String accountId) {
        if (isStub(resource.getPhysicalId(), resource.getAttributes())) {
            return Map.of();
        }
        return registry.forType(resource.getResourceType())
                .map(owner -> owner.recoverMissingAttributes(resource, region, accountId)).orElse(Map.of());
    }

    public boolean requiresOwnershipRecovery(StackResource resource) {
        return !isStub(resource.getPhysicalId(), resource.getAttributes())
                && registry.forType(resource.getResourceType())
                .map(owner -> owner.requiresOwnershipRecovery(resource)).orElse(false);
    }

    public void recoverOwnership(StackResource resource, JsonNode properties, ProvisionContext context) {
        registry.forType(resource.getResourceType())
                .ifPresent(owner -> owner.recoverOwnership(resource, properties, context));
    }

    /**
     * Provisions a single resource and returns the populated StackResource (physical id and
     * attributes set).
     *
     * <p>A resource type with no provisioner is stubbed: a synthetic physical id, an
     * {@code arn:<partition>:stub:::<LogicalId>} ARN attribute and {@code CREATE_COMPLETE}, logged at warn and
     * carrying a status reason saying nothing was created. With
     * {@code floci.services.cloudformation.allow-stub-unsupported-resource-types} off it comes back
     * {@code CREATE_FAILED} instead, with no physical id.
     *
     * <p>A resource whose properties set one that Floci accepts and does not apply, as
     * {@link CfnIgnoredProperties} lists them, is provisioned without it, logged at warn and carrying
     * a status reason that names it, unless it gives a value of {@link CfnNoEffectValues}. With
     * {@code floci.services.cloudformation.allow-ignored-properties} off it comes back
     * {@code CREATE_FAILED} instead, before anything is provisioned.
     */
    public StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                   CloudFormationTemplateEngine engine, String region, String accountId,
                                   String stackName) {
        return provision(logicalId, resourceType, properties, engine, region, accountId, stackName,
                null, Map.of());
    }

    public StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                   CloudFormationTemplateEngine engine, String region, String accountId,
                                   String stackName, String existingPhysicalId,
                                   Map<String, String> existingAttributes) {
        return provision(logicalId, resourceType, properties, engine, region, accountId, stackName,
                existingPhysicalId, existingAttributes, event -> {}, null);
    }

    public StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                   CloudFormationTemplateEngine engine, String region, String accountId,
                                   String stackName, String existingPhysicalId,
                                   Map<String, String> existingAttributes, Consumer<StackEvent> progress,
                                   JsonNode priorProperties) {
        return provision(logicalId, resourceType, properties, engine, region, accountId, stackName,
                existingPhysicalId, existingAttributes, progress, priorProperties, null);
    }

    /**
     * {@code priorProperties} are the resource's properties in the previous template, unresolved,
     * or null when there is none; see {@link ProvisionContext#previouslyDeclared(String)}.
     * {@code changes} is what the engine found changed in them, or null when it made no statement;
     * see {@link ProvisionContext#changes(String, JsonNode)}.
     */
    public StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                   CloudFormationTemplateEngine engine, String region, String accountId,
                                   String stackName, String existingPhysicalId,
                                   Map<String, String> existingAttributes, Consumer<StackEvent> progress,
                                   JsonNode priorProperties, PropertyChanges changes) {
        return provision(logicalId, resourceType, properties, engine, region, accountId, stackName,
                existingPhysicalId, existingAttributes, progress, priorProperties, changes, null, null);
    }

    /**
     * The same with the permissions boundary a delegation registered for whoever created the stack,
     * which the role provisioner applies to a role it creates, and {@code priorEngine}, which
     * resolves {@code priorProperties} with the previous deployment's parameters; see
     * {@link ProvisionContext}.
     */
    public StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                   CloudFormationTemplateEngine engine, String region, String accountId,
                                   String stackName, String existingPhysicalId,
                                   Map<String, String> existingAttributes, Consumer<StackEvent> progress,
                                   JsonNode priorProperties, PropertyChanges changes,
                                   String delegatedRoleBoundaryArn, CloudFormationTemplateEngine priorEngine) {
        return provision(logicalId, resourceType, properties, engine, region, accountId, stackName,
                existingPhysicalId, existingAttributes, progress, priorProperties, changes,
                delegatedRoleBoundaryArn, priorEngine, null, null);
    }

    public StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                   CloudFormationTemplateEngine engine, String region, String accountId,
                                   String stackName, String existingPhysicalId,
                                   Map<String, String> existingAttributes, Consumer<StackEvent> progress,
                                   JsonNode priorProperties, JsonNode updatePolicy, JsonNode priorUpdatePolicy) {
        return provision(logicalId, resourceType, properties, engine, region, accountId, stackName,
                existingPhysicalId, existingAttributes, progress, priorProperties, null,
                null, null, updatePolicy, priorUpdatePolicy);
    }

    public StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                   CloudFormationTemplateEngine engine, String region, String accountId,
                                   String stackName, String existingPhysicalId,
                                   Map<String, String> existingAttributes, Consumer<StackEvent> progress,
                                   JsonNode priorProperties, PropertyChanges changes,
                                   String delegatedRoleBoundaryArn, CloudFormationTemplateEngine priorEngine,
                                   JsonNode updatePolicy, JsonNode priorUpdatePolicy) {
        return provision(logicalId, resourceType, properties, engine, region, accountId, stackName,
                existingPhysicalId, existingAttributes, progress, priorProperties, changes,
                delegatedRoleBoundaryArn, priorEngine, updatePolicy, priorUpdatePolicy, null);
    }

    /** For an operation that may replace the resource. */
    public StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                   CloudFormationTemplateEngine engine, String region, String accountId,
                                   String stackName, String existingPhysicalId,
                                   Map<String, String> existingAttributes, Consumer<StackEvent> progress,
                                   JsonNode priorProperties, PropertyChanges changes,
                                   String delegatedRoleBoundaryArn, CloudFormationTemplateEngine priorEngine,
                                   JsonNode updatePolicy, JsonNode priorUpdatePolicy, String updateReplacePolicy) {
        return provision(logicalId, resourceType, properties, engine, region, accountId, stackName,
                existingPhysicalId, existingAttributes, progress, priorProperties, changes,
                delegatedRoleBoundaryArn, priorEngine, updatePolicy, priorUpdatePolicy, updateReplacePolicy, false);
    }

    /**
     * @param updateReplacePolicy the {@code UpdateReplacePolicy} the template gives the resource, or null
     * @param refusesReplacement whether the operation may not replace a resource ({@link ProvisionContext})
     */
    public StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                   CloudFormationTemplateEngine engine, String region, String accountId,
                                   String stackName, String existingPhysicalId,
                                   Map<String, String> existingAttributes, Consumer<StackEvent> progress,
                                   JsonNode priorProperties, PropertyChanges changes,
                                   String delegatedRoleBoundaryArn, CloudFormationTemplateEngine priorEngine,
                                   JsonNode updatePolicy, JsonNode priorUpdatePolicy, String updateReplacePolicy,
                                   boolean refusesReplacement) {
        return provision(logicalId, resourceType, properties, engine, region, accountId, stackName,
                existingPhysicalId, existingAttributes, progress, priorProperties, changes,
                delegatedRoleBoundaryArn, priorEngine, updatePolicy, priorUpdatePolicy, updateReplacePolicy,
                refusesReplacement, true, false);
    }

    public StackResource provisionPreviousProperties(StackResource previous, JsonNode properties, CloudFormationTemplateEngine engine,
            String region, String accountId, String stackName, Consumer<StackEvent> progress, JsonNode priorProperties,
            PropertyChanges changes, String delegatedRoleBoundaryArn, CloudFormationTemplateEngine priorEngine) {
        return provision(previous.getLogicalId(), previous.getResourceType(), properties, engine, region, accountId,
                stackName, previous.getPhysicalId(), previous.getAttributes(), progress, priorProperties, changes,
                delegatedRoleBoundaryArn, priorEngine, null, null, null, false, false, true);
    }

    /**
     * {@code inStack} is false for Cloud Control's requests, which have no stack events to
     * name an ignored property in, so the properties Floci does not apply are neither named nor refused.
     */
    private StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                   CloudFormationTemplateEngine engine, String region, String accountId,
                                   String stackName, String existingPhysicalId,
                                   Map<String, String> existingAttributes, Consumer<StackEvent> progress,
                                   JsonNode priorProperties, PropertyChanges changes,
                                   String delegatedRoleBoundaryArn, CloudFormationTemplateEngine priorEngine,
                                   boolean inStack) {
        return provision(logicalId, resourceType, properties, engine, region, accountId, stackName,
                existingPhysicalId, existingAttributes, progress, priorProperties, changes,
                delegatedRoleBoundaryArn, priorEngine, null, null, null, false, inStack, false);
    }

    private StackResource provision(String logicalId, String resourceType, JsonNode properties,
                                   CloudFormationTemplateEngine engine, String region, String accountId,
                                   String stackName, String existingPhysicalId,
                                   Map<String, String> existingAttributes, Consumer<StackEvent> progress,
                                   JsonNode priorProperties, PropertyChanges changes,
                                   String delegatedRoleBoundaryArn, CloudFormationTemplateEngine priorEngine,
                                   JsonNode updatePolicy, JsonNode priorUpdatePolicy, String updateReplacePolicy,
                                   boolean refusesReplacement, boolean inStack, boolean restores) {
        StackResource resource = new StackResource();
        resource.setLogicalId(logicalId);
        resource.setResourceType(resourceType);
        resource.setPhysicalId(existingPhysicalId);
        if (existingAttributes == null) {
            existingAttributes = Map.of();
        }
        resource.setAttributes(new HashMap<>(existingAttributes));
        resource.getAttributes().remove(CfnRollback.ROLLBACK_DELETED_ATTR);
        boolean unfinished = CfnHandlerWork.begin(resource);
        // The attributes that its provisioner finds, once that runs.
        AtomicReference<Map<String, String>> found = new AtomicReference<>();

        try {
            // First, as a provisioner takes back what the resource still owes a delete.
            leaveRemade(resource).forEach((physicalId, reason) ->
                    ProvisionContext.report(progress, physicalId, "DELETE_SKIPPED", reason));
            CfnResourceProvisioner owner = registry.forType(resourceType).orElse(null);
            if (owner != null) {
                List<String> ignored = inStack
                        ? Stream.concat(withoutNoEffectValues(CfnIgnoredProperties.setIn(resourceType, properties),
                                logicalId, resourceType, properties, engine).stream(),
                                owner.ignoredProperties(resourceType, properties, engine).stream()).toList()
                        : List.of();
                if (!ignored.isEmpty() && !ignoredPropertiesAllowed()) {
                    // Before the provisioner runs, so nothing is created for a resource the stack
                    // then rolls back.
                    throw new AwsException("ValidationError", ignoredPropertiesMessage(resourceType, ignored), 400);
                }
                if (inStack) {
                    CfnStackTags.requireTemplateTags(resourceType, properties, engine);
                }
                CfnHandlerWork handlerWork = new CfnHandlerWork(access, handlers, owner, restores);
                handlerWork.follows(existingPhysicalId, existingAttributes);
                ProvisionContext ctx = new ProvisionContext(engine, region, accountId, stackName, existingPhysicalId,
                        progress, priorProperties, changes, delegatedRoleBoundaryArn, priorEngine,
                        updatePolicy, priorUpdatePolicy, new CfnPassedRoles(access, restores), handlerWork,
                        updateReplacePolicy, refusesReplacement);
                // Read on every provision, before the provisioner runs, so a missing or malformed table
                // fails ahead of any side effect, on a create as on an update.
                boolean engineRecords = CfnReplacementPolicy.engineRecords(resourceType) && ctx.isUpdate();
                String chosenId = ctx.isUpdate() ? null
                        : chosenIds.of(resourceType, accountId, region, stackName, logicalId);
                Runnable provision = () -> {
                    if (ctx.isUpdate()) {
                        ReplacementCleanup.endRollbackRetry(resource);
                    }
                    found.set(new HashMap<>(resource.getAttributes()));
                    ChosenResourceId.during(chosenId, () -> provision(owner, resource, properties, ctx, restores));
                };
                boolean asksForWork = handlerWork.asks(resourceType);
                boolean asksItself = access.enforces() && owner.requiresItsRequests(resourceType);
                boolean owed = owner.requiresUpdateRecovery(resource) || CfnHandlerWork.owesUndo(resource)
                        || engine.goesBack() && keepsStableState(resource);
                CfnHandlerWork.beginOwedUndo(resource, restores);
                boolean recovers = (asksForWork || asksItself) && owed;
                if (unfinished || owed) {
                    handlerWork.writeAll();
                }
                boolean passesRoles = ctx.checksPassedRoles() && CfnRoleRequests.types().contains(resourceType);
                if (asksForWork || asksItself || passesRoles) {
                    // What is checked is what the provisioner then gets, whatever changes meanwhile.
                    engine.readingOnce(() -> {
                        if (asksForWork && !handlerWork.require(resource, properties, ctx, unfinished, recovers)) {
                            return;
                        }
                        if (asksItself && !handlerWork.changes(resource, properties, ctx, unfinished, recovers)) {
                            return;
                        }
                        if (passesRoles) {
                            ctx.passRoles(resource, properties, CfnRoleRequests.of(resourceType, properties, engine));
                        }
                        provision.run();
                    });
                } else {
                    provision.run();
                }
                // A provisioner that migrated a stub without writing its own Arn would leave the
                // stub's, and the real resource would read as a stub on its next update.
                String arn = resource.getAttributes().get("Arn");
                if (stubLogicalId(arn) != null) {
                    resource.getAttributes().remove("Arn");
                }
                // The service is back on, so the real resource has every attribute it declares.
                resource.getAttributes().remove(CloudFormationTemplateEngine.SERVICE_DISABLED_ATTR);
                // An engine row of replacement-policy.tsv: the dispatcher records the replacement, with the
                // attributes from before the update. A type moves to engine only when its provisioner
                // changed nothing but __Floci keys before its own snapshot; of those ReplacementCleanup
                // restores __FlociUses*, *TagKeys and the records it names, from before the update.
                if (engineRecords) {
                    ReplacementCleanup.record(resource, ctx, existingAttributes,
                            !existingPhysicalId.equals(resource.getPhysicalId()),
                            !InPlaceCfnLifecycle.changedInPlace(resource));
                }
                if (!ignored.isEmpty()) {
                    // Warn and give a status reason, as for a stub: the resource reports success while
                    // the properties named here had no effect.
                    LOG.warnv("Resource {0} ({1}) sets properties Floci does not apply: {2}. Set "
                                    + "floci.services.cloudformation.allow-ignored-properties=false to fail "
                                    + "the resource instead.",
                            logicalId, resourceType, String.join(", ", ignored));
                    String reason = ignoredPropertiesMessage(resourceType, ignored)
                            + (ignored.size() == 1 ? " It was accepted and has no effect."
                                    : " They were accepted and have no effect.");
                    resource.setStatusReason(resource.getStatusReason() == null ? reason
                            : resource.getStatusReason() + " " + reason);
                }
            } else if (registry.isServiceDisabled(resourceType) && existingPhysicalId != null
                    && !isStub(existingPhysicalId, resource.getAttributes())) {
                // A real resource a stack created while the service was on. Stubbing it would
                // replace its physical id and the stack would lose the entity, so refuse instead.
                throw new AwsException("ValidationError", "The service for " + resourceType
                        + " is disabled, so the existing resource " + existingPhysicalId
                        + " cannot be updated.", 400);
            } else if (!mayStub(resourceType)) {
                // Before the physical id below is assigned, so the Cloud Control path sees a
                // resource with none and reports this message rather than a success. On the stack
                // path the catch below turns it into CREATE_FAILED with the same sentence, which
                // rolls the stack back.
                throw new AwsException("ValidationError", unavailableResourceTypeMessage(resourceType), 400);
            } else {
                // Warn, not debug, and a status reason on the resource: the stub reports
                // CREATE_COMPLETE while creating nothing, so without both the stack is
                // indistinguishable from one where every resource was really provisioned. The
                // reason reaches DescribeStackEvents through the event CloudFormationService
                // already builds from it.
                if (registry.isServiceDisabled(resourceType)) {
                    LOG.warnv("Stubbing resource type {0} ({1}): its service is disabled, so nothing "
                                    + "is created for it. {2}",
                            resourceType, logicalId, enableServiceHint(resourceType));
                } else if (!stubUnsupportedResourceTypesAllowed()) {
                    LOG.infov("Stubbing unsupported resource type {0} ({1}): nothing is created "
                                    + "for it, and floci.services.cloudformation."
                                    + "stubbed-resource-types names it.",
                            resourceType, logicalId);
                } else {
                    LOG.warnv("Stubbing unsupported resource type {0} ({1}): nothing is created "
                                    + "for it. Set floci.services.cloudformation."
                                    + "allow-stub-unsupported-resource-types=false to fail the "
                                    + "stack instead.",
                            resourceType, logicalId);
                }
                resource.setStatusReason(unavailableResourceTypeMessage(resourceType)
                        + " It was stubbed and nothing was created for it.");
                resource.setPhysicalId(logicalId + "-" + UUID.randomUUID().toString().substring(0, 8));
                resource.getAttributes().put("Arn", stubArn(region, logicalId));
                if (registry.isServiceDisabled(resourceType)) {
                    resource.getAttributes().put(CloudFormationTemplateEngine.SERVICE_DISABLED_ATTR, "true");
                }
            }
            resource.setStatus("CREATE_COMPLETE");
        } catch (Exception e) {
            LOG.warnv("Failed to provision {0} ({1}): {2}", resourceType, logicalId, e.getMessage());
            resource.setStatus("CREATE_FAILED");
            resource.setStatusReason(e.getMessage());
            resource.setErrorCode(e instanceof AwsException failure ? failure.getErrorCode() : null);
            if (!restores && ProvisionContext.isUpdate(existingPhysicalId)
                    && wroteNothing(resource, existingPhysicalId, existingAttributes, found.get())) {
                // What an earlier update left is there as before, and to undo that takes what that one did, not this.
                resource.setAttributes(new HashMap<>(existingAttributes));
                resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, CfnRollback.WROTE_NOTHING);
            }
            CfnHandlerWork.failed(resource, existingPhysicalId);
        }
        if (!restores && handlers.enforces() && ProvisionContext.isUpdate(existingPhysicalId)
                && !CfnRollback.WROTE_NOTHING.equals(
                        resource.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR))) {
            CfnHandlerWork.keepRecords(resource, existingPhysicalId, existingAttributes);
        }
        ReplacementCleanup.keepIdentities(resource, accountId, identities);
        return resource;
    }

    /**
     * Whether a failed update is known to have written nothing: its provisioner did not run, or keeps a record of what
     * it changes before it does, and has none but that of an earlier update. One that leaves the undo to the stack may
     * have dropped that one first, as the record of the tags is before it runs. Any such record is of this update.
     *
     * @param existing what the resource had, with what an earlier update is undone from
     * @param found    what the provisioner found, or null where it did not run
     */
    private boolean wroteNothing(StackResource resource, String existingPhysicalId, Map<String, String> existing,
                                 Map<String, String> found) {
        if (found == null) {
            return true;
        }
        StackResource before = new StackResource();
        before.setResourceType(resource.getResourceType());
        before.setAttributes(existing);
        return existingPhysicalId.equals(resource.getPhysicalId()) && !MovedTags.recorded(resource)
                && registry.forType(resource.getResourceType())
                        .filter(owner -> owner.retainsFailedUpdateState(resource)
                                ? CfnHandlerWork.recordedNothing(resource, found)
                                : owner.leavesUndoToTheStack(before) && CfnHandlerWork.addedNothing(resource, found))
                        .isPresent();
    }

    private static void provision(CfnResourceProvisioner owner, StackResource resource, JsonNode properties,
                                  ProvisionContext ctx, boolean restores) {
        ObjectNode told = CfnHandlerAccess.told(resource.getResourceType(), properties,
                value -> ctx.engine().resolveNode(value));
        ctx.handlerWork().names(told);
        // After every check of what the stack's role or the caller may do: CloudFormation gives these, not they.
        Map<String, String> ownTags = CfnStackTags.own(resource.getResourceType(), ctx.stackOwnTags(resource));
        JsonNode given = CfnStackTags.merged(resource.getResourceType(), properties, ownTags, ctx.engine());
        Map<String, String> tags = MovedTags.given(resource, given, ctx);
        Map<String, String> before = new HashMap<>(resource.getAttributes());
        ctx.handlerWork().noteTags(resource, ctx);
        try {
            SystemTags.during(ownTags.keySet(), () -> owner.provision(resource, given, ctx));
        } catch (RuntimeException e) {
            String undeleted = ReplacementCleanup.undeletedByRollback(resource);
            if (undeleted != null) {
                // Its provisioner rolled a replacement back, and all that is left is a new resource to delete.
                ReplacementCleanup.endRollbackRetry(resource);
                ProvisionContext.report(ctx.progress(), undeleted, "DELETE_FAILED", Objects.requireNonNullElse(
                        resource.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR), e.getMessage()));
            }
            if (!Objects.equals(resource.getPhysicalId(), ctx.priorPhysicalId())) {
                CfnHandlerAccess.keep(resource, told);
            }
            SystemTags.during(CfnStackTags.ownKeys(resource.getResourceType()),
                    () -> owner.undoFailedCreate(resource, ctx, e));
            ChangedMembers.note(resource, owner, before);
            // The record of an earlier update, which this one never came to replace, is no sign that this one wrote.
            if (!restores && keptItsPlace(resource, properties, ctx)) {
                boolean recordedNothing = CfnHandlerWork.recordedNothing(resource, before);
                if (resource.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR)
                        || !recordedNothing && (owner.leavesUndoToTheStack(resource)
                                || (ctx.handlerWork().changeStands() || MovedTags.recorded(resource))
                                        && !CfnRollbackPolicy.replays(resource.getResourceType()))) {
                    CfnHandlerWork.oweUndo(resource);
                } else if (CfnRollbackPolicy.replays(resource.getResourceType())
                        && !(e instanceof CfnRequestRefusedException)
                        && !(recordedNothing && (owner.leavesUndoToTheStack(resource)
                                || owner.retainsFailedUpdateState(resource)))) {
                    // These types ask for all they need before they write, so a refusal left nothing to undo.
                    CfnHandlerWork.oweReplay(resource);
                }
            }
            throw e;
        }
        ChangedMembers.note(resource, owner, before);
        CfnHandlerAccess.keep(resource, told);
        MovedTags.keep(resource, tags);
        if (ctx.leavesTags(resource)) {
            // A tag that a skipped rollback left is still there, and the record has the update that changes the tags
            // take it, so it stays as well.
            before.forEach((key, value) -> {
                if (CfnHandlerWork.recordsTags(key)) {
                    resource.getAttributes().put(key, value);
                }
            });
        }
    }

    /**
     * Whether a failed update changed the resource in place, as far as it got, and its provisioner has not undone it.
     * One made again under the same physical ID is owed to the next cleanup instead.
     */
    private static boolean keptItsPlace(StackResource resource, JsonNode properties, ProvisionContext ctx) {
        Map<String, String> attributes = resource.getAttributes();
        return ctx.isUpdate() && !isStub(ctx.priorPhysicalId(), attributes)
                && ctx.priorPhysicalId().equals(resource.getPhysicalId())
                && !ctx.changes(resource.getResourceType(), properties).requiresReplacement()
                && !attributes.containsKey(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR)
                && !ReplacementCleanup.owedPhysicalIds(resource).contains(resource.getPhysicalId());
    }

    /**
     * Refuses a reserved key among the {@code Tags} a Cloud Control create gives its resource, as the service's create
     * request refuses it. Only the keys the desired state gives are read. A resource of a stack is not checked here:
     * CloudFormation refuses those itself, at the resource, with its own reason.
     */
    private static void requireNoReservedDesiredTags(String resourceType, JsonNode properties,
                                                     CloudFormationTemplateEngine engine) {
        String pointer = CfnHandlerRequests.tagPointer(resourceType);
        if (properties == null || pointer == null) {
            return;
        }
        List<String> keys = desiredTagKeys(pointer, properties, engine);
        String operation = createAction(resourceType);
        if (!keys.isEmpty() && operation != null) {
            ReservedTagKeys.requireNone(operation, keys, List.of(), false);
        }
    }

    /** The same for an update, of the keys it gives that the resource did not have. */
    private static void requireNoNewReservedTags(String resourceType, JsonNode properties, JsonNode priorProperties,
                                                 CloudFormationTemplateEngine engine) {
        String pointer = CfnHandlerRequests.tagPointer(resourceType);
        String operation = tagAction(resourceType);
        if (properties == null || pointer == null || operation == null) {
            return;
        }
        List<String> keys = new ArrayList<>(desiredTagKeys(pointer, properties, engine));
        if (priorProperties != null) {
            keys.removeAll(desiredTagKeys(pointer, priorProperties, engine));
        }
        ReservedTagKeys.requireNone(operation, keys, List.of(), false);
    }

    /**
     * The keys the desired state gives at {@code pointer}, the type's tag property: a top-level {@code Tags}, or the
     * {@code Tags} of each element of a list of tag specifications, or of the one at an index.
     */
    private static List<String> desiredTagKeys(String pointer, JsonNode properties, CloudFormationTemplateEngine engine) {
        String[] segments = pointer.substring(1).split("/");
        List<JsonNode> holders = new ArrayList<>();
        if (segments.length == 1) {
            holders.add(properties);
        } else if (segments.length == 3 && properties.has(segments[0])) {
            JsonNode specs = engine.resolveNode(properties.get(segments[0]));
            if (specs != null && specs.isArray()) {
                for (int i = 0; i < specs.size(); i++) {
                    if ("*".equals(segments[1]) || segments[1].equals(String.valueOf(i))) {
                        holders.add(specs.get(i));
                    }
                }
            }
        }
        List<String> keys = new ArrayList<>();
        holders.forEach(holder -> keys.addAll(
                ProvisionContext.resolveTags(holder, segments[segments.length - 1], engine).keySet()));
        return keys;
    }

    /**
     * The create action a Cloud Control create of the type is refused under: its create in the namespace its tagging
     * actions name, else the first create of the handler, so a type is never left unchecked for want of a match.
     */
    private static String createAction(String resourceType) {
        List<String> create = CfnHandlerPermissions.of(resourceType, CfnHandlerPermissions.Handler.CREATE)
                .orElse(List.of());
        Optional<String> namespace = CfnHandlerPermissions.tagging(resourceType)
                .map(CfnHandlerPermissions.Tagging::permissions)
                .filter(permissions -> !permissions.isEmpty() && permissions.get(0).indexOf(':') > 0)
                .map(permissions -> permissions.get(0).substring(0, permissions.get(0).indexOf(':')));
        return create.stream().filter(action -> action.contains(":Create") && namespace.isPresent()
                        && action.startsWith(namespace.get() + ":")).findFirst()
                .or(() -> create.stream().filter(action -> action.contains(":Create")).findFirst())
                .orElseGet(() -> create.isEmpty() ? null : create.get(0));
    }

    /** The action an update that adds a tag is refused under, or its create action where the type names none. */
    private static String tagAction(String resourceType) {
        return CfnHandlerRequests.needs(resourceType, Work.TAG).stream()
                .map(CfnHandlerRequests.Need::action).findFirst().orElseGet(() -> createAction(resourceType));
    }

    /**
     * The {@code Arn} attribute of the stub for {@code logicalId} in a stack of {@code region}, in that
     * Region's partition: {@code arn:<partition>:stub:::<LogicalId>}.
     */
    static String stubArn(String region, String logicalId) {
        return AwsArnUtils.Arn.global(AwsRegions.partitionFor(region), STUB_ARN_SERVICE, "", logicalId).toString();
    }

    /**
     * The logical id a stub {@code Arn} attribute names, or null when {@code arn} is not a stub's. The
     * partition is not compared: a stack an older Floci stubbed carries {@code aws} whatever its Region.
     */
    static String stubLogicalId(String arn) {
        if (!AwsArnUtils.isArn(arn)) {
            return null;
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        boolean stub = STUB_ARN_SERVICE.equals(parsed.service()) && parsed.region().isEmpty()
                && parsed.accountId().isEmpty() && !parsed.resource().isEmpty();
        return stub ? parsed.resource() : null;
    }

    /**
     * Whether this resource is a dispatcher stub, which names nothing that exists: a stub {@code Arn},
     * the stub's own {@code <LogicalId>-<8 hex>} id and internal {@code __Floci} attributes only.
     * A real resource an older Floci migrated without dropping the stub's {@code Arn} fails the id
     * or attribute check, so it does not read as one.
     */
    public static boolean isStub(String physicalId, Map<String, String> attributes) {
        String logicalId = stubLogicalId(attributes.get("Arn"));
        if (logicalId == null) {
            return false;
        }
        if (physicalId == null || !physicalId.matches(Pattern.quote(logicalId) + "-[0-9a-f]{8}")) {
            return false;
        }
        for (String key : attributes.keySet()) {
            if (!"Arn".equals(key) && !key.startsWith("__Floci")) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether a resource of {@code resourceType}, which nothing serves, may be stubbed: any type may by default, and
     * only the ones {@code floci.services.cloudformation.stubbed-resource-types} names once that is turned off.
     */
    private boolean mayStub(String resourceType) {
        return stubUnsupportedResourceTypesAllowed() || config.services().cloudformation().stubbedResourceTypes()
                .orElse(List.of()).contains(resourceType);
    }

    /**
     * Whether every resource type with no provisioner may be stubbed. The dispatchers hand-built in
     * unit tests carry no config; absent configuration means the documented default, which here is
     * the lenient behaviour, so the test reads {@code config == null ||}.
     */
    private boolean stubUnsupportedResourceTypesAllowed() {
        return config == null || config.services().cloudformation().allowStubUnsupportedResourceTypes();
    }

    /**
     * Whether a resource may be provisioned while it sets a property Floci accepts and does not apply.
     * Absent configuration means the documented default, as for {@link #stubUnsupportedResourceTypesAllowed}.
     */
    private boolean ignoredPropertiesAllowed() {
        return config == null || config.services().cloudformation().allowIgnoredProperties();
    }

    private static List<String> withoutNoEffectValues(List<String> ignored, String logicalId, String resourceType,
                                                      JsonNode properties, CloudFormationTemplateEngine engine) {
        return ignored.stream().filter(property -> !CfnNoEffectValues.contains(resourceType, property, logicalId,
                properties.get(property), engine)).toList();
    }

    /** What Floci says about the properties of a resource it accepts and does not apply. */
    private static String ignoredPropertiesMessage(String resourceType, List<String> ignored) {
        return "Floci does not apply " + (ignored.size() == 1 ? "this property" : "these properties") + " of "
                + resourceType + ": " + String.join(", ", ignored) + ".";
    }

    /** What Floci says about a resource type it will not provision: unsupported, or its service is off. */
    private String unavailableResourceTypeMessage(String resourceType) {
        if (!registry.isServiceDisabled(resourceType)) {
            return unsupportedResourceTypeMessage(resourceType);
        }
        return "Resource type " + resourceType + " is not provisioned because its Floci service is disabled. "
                + enableServiceHint(resourceType);
    }

    private String enableServiceHint(String resourceType) {
        String flag = registry.serviceEnabledFlag(resourceType);
        return flag == null ? "Enable the service to provision it."
                : "Set " + flag + "=true to provision it.";
    }

    /** The one sentence Floci says about a resource type it has no provisioner for. */
    private static String unsupportedResourceTypeMessage(String resourceType) {
        return "Resource type " + resourceType + " is not supported by Floci.";
    }

    /**
     * Provisions a single resource with no enclosing CloudFormation stack, the Cloud Control
     * {@code CreateResource} path. Cloud Control DesiredState carries resolved values (no
     * intrinsics), so a minimal template engine suffices; any type a stack can create, Cloud
     * Control can too. A role carries {@code delegatedRoleBoundaryArn} unless it is null, as in a stack.
     */
    public StackResource provisionStandalone(String resourceType, JsonNode properties, String region,
                                             String accountId, String delegatedRoleBoundaryArn) {
        CloudFormationTemplateEngine engine = CloudFormationTemplateEngine.standalone(accountId, region,
                STANDALONE_STACK, objectMapper,
                value -> dynamicReferences.resolveDynamicReferences(value, region, false));
        requireNoReservedDesiredTags(resourceType, properties, engine);
        StackResource resource = provision(STANDALONE_RESOURCE, resourceType, properties, engine, region, accountId,
                STANDALONE_STACK, null, Map.of(), event -> {}, null, null, delegatedRoleBoundaryArn, null, false);
        // No stack wraps a Cloud Control create, so it commits here; its attributes are kept for the
        // DeleteResource that follows, which must delete rather than undo the create.
        if (resource != null && !"CREATE_FAILED".equals(resource.getStatus())) {
            CfnRollback.commitCreate(resource);
        }
        return resource;
    }

    /**
     * Updates in place a resource {@link #provisionStandalone} created, the Cloud Control {@code UpdateResource} path,
     * from {@code priorProperties} to {@code properties}, with everything asked that a stack's update asks. The caller
     * refuses a change of a create-only property; one its provisioner finds to need a new resource is refused here.
     *
     * <p>A failed update comes back {@code CREATE_FAILED} with the physical id it had and with the attributes to keep:
     * those it had, and what the attempt left for a later update or delete to clean up. As in AWS, what the attempt had
     * already changed stays changed, unless the provisioner undoes it, and the next update then writes every property.
     */
    public StackResource updateStandalone(String resourceType, JsonNode properties, JsonNode priorProperties,
                                          String region, String accountId, String physicalId,
                                          Map<String, String> attributes, String delegatedRoleBoundaryArn) {
        CloudFormationTemplateEngine engine = CloudFormationTemplateEngine.standalone(accountId, region,
                STANDALONE_STACK, objectMapper,
                value -> dynamicReferences.resolveDynamicReferences(value, region, false));
        requireNoNewReservedTags(resourceType, properties, priorProperties, engine);
        StackResource former = new StackResource();
        former.setResourceType(resourceType);
        former.setPhysicalId(physicalId);
        former.setAttributes(new HashMap<>(attributes));
        PropertyChanges changes = PropertyChanges.between(resourceType, true, priorProperties, properties, null, null,
                false);
        StackResource updated = provision(STANDALONE_RESOURCE, resourceType, properties, engine, region, accountId,
                STANDALONE_STACK, physicalId, attributes, event -> {}, priorProperties,
                requiresUpdateRecovery(former) ? changes.rewritingUnchanged() : changes,
                delegatedRoleBoundaryArn, null, null, null, null, true, false, false);
        if ("CREATE_FAILED".equals(updated.getStatus())) {
            if (CfnExceptions.REPLACEMENT_REFUSED.equals(updated.getStatusReason())) {
                updated.setStatusReason("The change needs a new resource, which UpdateResource does not make.");
            }
            return failedStandaloneUpdate(former, updated, region);
        }
        UpdateCleanupResult cleanup = completeUpdate(updated, region);
        while (cleanup.applicable() && !cleanup.complete() && cleanup.attempts() < UpdateCleanupResult.MAX_ATTEMPTS) {
            cleanup = completeUpdate(updated, region);
        }
        if (cleanup.applicable() && !cleanup.complete()) {
            LOG.warnv("Could not delete {0} {1}, which an update displaced: {2}", resourceType,
                    cleanup.previousPhysicalId(), cleanup.failureReason());
            leaveOwedDelete(updated, cleanup.failureReason());
        }
        clearUpdate(updated);
        CfnRollback.commitCreate(updated);
        return updated;
    }

    /**
     * What is kept of a failed update. One whose provisioner has undone it, or did not run, owes nothing of it. Any
     * other is undone where the provisioner has a record of it, and else, as where that is refused, stays owed.
     */
    private StackResource failedStandaloneUpdate(StackResource former, StackResource attempted, String region) {
        if (!retainsFailedUpdateState(attempted)) {
            mergeFailedUpdateResourceTracking(former, attempted);
            former.setLogicalId(attempted.getLogicalId());
            former.setStatus(attempted.getStatus());
            former.setStatusReason(attempted.getStatusReason());
            former.setErrorCode(attempted.getErrorCode());
            return former;
        }
        if (attempted.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR) != null) {
            oweAsBefore(attempted);
            return attempted;
        }
        attempted.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR);
        try {
            rollbackUpdate(attempted, region, event -> {});
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not undo the failed update of {0} {1}", attempted.getResourceType(),
                    former.getPhysicalId());
            oweUndo(attempted);
        }
        return attempted;
    }

    /** A name of the form {@link #provisionStandalone} generates for a resource whose properties give it none. */
    public String generateStandaloneName(String resourceType, JsonNode properties) {
        String generated = ProvisionContext.generatePhysicalName(STANDALONE_STACK, STANDALONE_RESOURCE, 0, false);
        return registry.forType(resourceType)
                .map(owner -> owner.generatedName(resourceType, properties, generated)).orElse(generated);
    }

    /**
     * Deletes a resource by type and physical id with no enclosing stack, the Cloud Control
     * {@code DeleteResource} path, with the attributes recorded when the resource was created:
     * custom resources, EKS nodegroups and IAM inline policies cannot be deleted from type and
     * physical id alone, so without these their delete silently no-ops.
     */
    public void deleteStandalone(String resourceType, String identifier, String region,
                                 Map<String, String> attributes) {
        StackResource resource = new StackResource();
        resource.setResourceType(resourceType);
        resource.setPhysicalId(identifier);
        resource.setAttributes(new HashMap<>(attributes == null ? Map.of() : attributes));
        delete(resource, region);
    }

    /**
     * Deletes a provisioned resource. The owning provisioner gets the whole resource, so an
     * attribute-aware delete can read its create-time attributes, and an exact type match always
     * beats the {@code Custom::} fallback the registry applies.
     */
    public void delete(StackResource resource, String region) {
        delete(resource, region, null);
    }

    /**
     * Keeps what tells the entity of a resource whose delete just failed from one made later under the same name, for
     * {@link #replacedSinceDeleteFailed}; see {@link CfnEntityIdentities#record}.
     */
    public void recordIdentity(StackResource resource, String region, String accountId) {
        if (!isStub(resource.getPhysicalId(), resource.getAttributes())) {
            identities.record(resource, region, accountId);
        }
    }

    /**
     * Why a delete retried after it failed leaves the entity alone, or empty when it goes ahead; see
     * {@link CfnEntityIdentities#replacedSince}.
     *
     * @throws IllegalStateException when the entity cannot be read to tell
     */
    public Optional<String> replacedSinceDeleteFailed(StackResource resource, String region, String accountId) {
        if (isStub(resource.getPhysicalId(), resource.getAttributes())) {
            return Optional.empty();
        }
        return identities.replacedSince(resource, region, accountId);
    }

    /**
     * Whether the resource has what the last stable state had in its place, which an update back to that state puts
     * back also where the failed updates left the resource itself as it was then.
     */
    public boolean keepsStableState(StackResource resource) {
        return CfnRollback.keepsStableState(resource);
    }

    /**
     * Whether the rollback of {@code resource}, or a retry of it, still has to take away what the update made in another
     * place than the one the resource had.
     */
    public boolean undoesMove(StackResource resource) {
        return ReplacementCleanup.rollbackDeletes(resource) != null;
    }

    /** @see CfnResourceProvisioner#holdsWhatItWrote */
    public boolean holdsWhatItWrote(StackResource resource) {
        return registry.forType(resource.getResourceType()).filter(owner -> owner.holdsWhatItWrote(resource))
                .isPresent();
    }

    /**
     * The resources of {@code stack} that {@code resource} has to ask before it takes a policy off a target:
     * those still in the stack, other than itself, that kept a claim on what they wrote (see
     * {@link CfnWrittenPolicy}). Empty for almost every resource.
     */
    public List<StackResource> claimingPeers(StackResource resource, Stack stack) {
        return stack.readResources(resources -> CfnWrittenPolicy.claimingPeers(resource, resources));
    }

    /**
     * Whether the policy of each target that {@code resource} shares with one of its {@link #claimingPeers} goes with
     * another one of these, that {@code goes} later.
     */
    public boolean goesWithPeers(StackResource resource, Stack stack, Predicate<StackResource> goes) {
        return CfnWrittenPolicy.goesWithPeers(resource, claimingPeers(resource, stack), goes);
    }

    /**
     * As {@link #delete(StackResource, String)}, with the claiming peers of the resource, for a provisioner that
     * leaves what another of them took over (a policy resource whose target an update moved to a new one).
     */
    public void delete(StackResource resource, String region, Collection<StackResource> peers) {
        if (isStub(resource.getPhysicalId(), resource.getAttributes())) {
            return;
        }
        String resourceType = resource.getResourceType();
        CfnResourceProvisioner owner = registry.forType(resourceType).orElse(null);
        if (owner != null) {
            requireDelete(resource, region);
            if (peers == null) {
                owner.delete(resource, region);
            } else {
                owner.delete(resource, region, peers);
            }
            return;
        }
        if (registry.isServiceDisabled(resourceType)
                && !isStub(resource.getPhysicalId(), resource.getAttributes())) {
            // Completing this delete would drop the stack's record of an entity still there.
            throw new AwsException("ValidationError", "The service for " + resourceType
                    + " is disabled, so " + resource.getPhysicalId() + " cannot be deleted.", 400);
        }
        delete(resourceType, resource.getPhysicalId(), region);
    }

    /**
     * Whether the create being rolled back took over what was there, which is as it was again now. {@code peers} are
     * the {@link #claimingPeers} of the resource.
     */
    public boolean undoTakeover(StackResource resource, String region, Collection<StackResource> peers) {
        CfnResourceProvisioner owner = registry.forType(resource.getResourceType()).orElse(null);
        if (owner == null) {
            return false;
        }
        ChangedMembers.leaveTheRest(resource, owner);
        return SystemTags.during(CfnStackTags.ownKeys(resource.getResourceType()),
                () -> owner.undoTakeover(resource, region, peers));
    }

    /** As above, for what the stack had when it was last stable ({@link CfnResourceProvisioner#putBackStableState}). */
    public boolean putBackStableState(StackResource resource, String region, Collection<StackResource> peers) {
        return registry.forType(resource.getResourceType())
                .filter(owner -> owner.putBackStableState(resource, region, peers)).isPresent();
    }

    /** Whether the create of the resource wrote over what was there, which is not back yet. */
    public boolean tookOver(StackResource resource) {
        return registry.forType(resource.getResourceType())
                .filter(owner -> resource.getAttributes().containsKey(owner.takeoverRecord())).isPresent();
    }

    /** Whether two resources of a stack name one entity; see {@link CfnResourceProvisioner#isSameEntity}. */
    public boolean isSameEntity(StackResource one, StackResource other) {
        return one.getResourceType().equals(other.getResourceType()) && one.getPhysicalId() != null
                && one.getPhysicalId().equals(other.getPhysicalId())
                && !isStub(one.getPhysicalId(), one.getAttributes())
                && registry.forType(one.getResourceType()).filter(owner -> owner.isSameEntity(one, other)).isPresent();
    }

    /** Whether another resource of {@code stack} still declares what {@code resource} made, so its delete keeps it. */
    public boolean isDeclaredElsewhere(StackResource resource, String region, Stack stack) {
        return registry.forType(resource.getResourceType())
                .map(owner -> owner.isDeclaredElsewhere(resource, region, () -> stack.resourcesSnapshot().values()))
                .orElse(false);
    }

    /**
     * Deletes a single resource by type and physical id. Failures propagate to the caller so the
     * stack transitions to DELETE_FAILED, matching AWS: deleting a non-empty S3 bucket raises
     * BucketNotEmpty and must not be reported as a successful stack deletion.
     */
    public void delete(String resourceType, String physicalId, String region) {
        CfnResourceProvisioner owner = registry.forType(resourceType).orElse(null);
        if (owner != null) {
            requireDelete(handlers.refusal(resourceType, Work.DELETE, physicalId, Map.of(), region));
            owner.delete(resourceType, physicalId, region);
            return;
        }
        // Warn for the same reason the create path does: the delete reports success over a type
        // nothing here removes, and at debug that is invisible at the default log level. The line
        // names the physical id without claiming a resource survives it: a stubbed type left
        // nothing behind.
        LOG.warnv("No delete implemented for resource type {0}: {1} is not removed here.",
                resourceType, physicalId);
    }

    /**
     * Why the stack operation being run may not have the handler of {@code resource} delete it, or empty when it may:
     * nothing is deleted for a stub. The requests the delete makes besides itself, a snapshot taken first, are asked
     * for too ({@link CfnResourceProvisioner#deleteRequests}): the handler's own permissions are met by any one of
     * the actions it lists, so one of them being allowed says nothing of the snapshot.
     */
    public Optional<String> deleteRefusal(StackResource resource, String region) {
        return isStub(resource.getPhysicalId(), resource.getAttributes()) ? Optional.empty()
                : handlers.refusal(resource.getResourceType(), Work.DELETE, resource.getPhysicalId(),
                        resource.getAttributes(), region)
                        .or(() -> registry.forType(resource.getResourceType())
                                .flatMap(owner -> owner.deleteRefusal(resource, region)))
                        .or(() -> deleteRequestRefusal(resource, region))
                        .map(reason -> CfnHandlerRefusals.reported(resource.getResourceType(), null, reason));
    }

    /** @throws AwsException {@code AccessDenied} with the {@link #deleteRefusal} where there is one */
    public void requireDelete(StackResource resource, String region) {
        requireDelete(deleteRefusal(resource, region));
    }

    /**
     * The {@code DeletionPolicy} a resource of {@code resourceType} has when its template sets none: the owner's
     * default, or null for {@code Delete}.
     */
    public String defaultDeletionPolicy(String resourceType, JsonNode properties) {
        return registry.forType(resourceType)
                .map(owner -> owner.defaultDeletionPolicy(resourceType, properties)).orElse(null);
    }

    private Optional<String> deleteRequestRefusal(StackResource resource, String region) {
        if (!access.enforces()) {
            return Optional.empty();
        }
        CfnResourceProvisioner owner = registry.forType(resource.getResourceType()).orElse(null);
        if (owner == null) {
            return Optional.empty();
        }
        for (Map.Entry<String, JsonNode> request : owner.deleteRequests(resource, region).entrySet()) {
            JsonNode bodies = request.getValue();
            try {
                for (JsonNode body : bodies.isArray() ? bodies : List.of(bodies)) {
                    access.require(request.getKey(), body, region);
                }
            } catch (AwsException refused) {
                if (!"AccessDenied".equals(refused.getErrorCode())) {
                    throw refused;
                }
                return Optional.of(refused.getMessage());
            }
        }
        return Optional.empty();
    }

    private static void requireDelete(Optional<String> refusal) {
        refusal.ifPresent(reason -> {
            throw new AwsException("AccessDenied", reason, 403);
        });
    }

    /**
     * Has the cleanup of {@code resource} keep what another resource of {@code stack} took over from it: two webhooks
     * that change names in one update, where the old name of the first is the new one of the second, or two rules of a
     * security group that change places, where each claims the rule of the other.
     */
    public void releaseTakenOver(StackResource resource, Stack stack) {
        if (ReplacementCleanup.hasReplacement(resource)) {
            Set<String> written = takenOver(resource, stack).keySet();
            List<Map<String, String>> peers = CfnWrittenPolicy.attributesOf(claimingPeers(resource, stack));
            ReplacementCleanup.release(resource, physicalId -> written.contains(physicalId)
                    || CfnWrittenPolicy.isClaimed(peers, physicalId));
        }
    }

    /**
     * Has the resource owe no delete any more for an entity that somebody removed and made again under its name since;
     * see {@link ReplacementCleanup#leaveRemade}.
     *
     * @return the physical ids of the entities left in place, each with the reason
     */
    public Map<String, String> leaveRemade(StackResource resource) {
        Map<String, String> left = ReplacementCleanup.leaveRemade(resource, identities);
        left.forEach((physicalId, reason) -> LOG.warnv("Left {0} of {1} in place: {2}", physicalId,
                resource.getLogicalId(), reason));
        return left;
    }

    /**
     * The logical ID of the resource of {@code stack} that took over the entity {@code resource} is about to delete:
     * one the update added under the name of a resource it removed. Empty when none did.
     */
    public Optional<String> takenOverBy(StackResource resource, Stack stack) {
        return Optional.ofNullable(takenOver(resource, stack).get(resource.getPhysicalId()));
    }

    /** What other resources of the type hold, physical ID to logical ID, for a type that writes over what is there. */
    private Map<String, String> takenOver(StackResource resource, Stack stack) {
        String type = resource.getResourceType();
        if (registry.forType(type).filter(owner -> owner.writesOverExisting(type)).isEmpty()) {
            return Map.of();
        }
        return stack.resourcesSnapshot().values().stream()
                .filter(peer -> peer != resource && type.equals(peer.getResourceType()) && peer.getPhysicalId() != null
                        && !"DELETE_COMPLETE".equals(peer.getStatus())
                        && !isStub(peer.getPhysicalId(), peer.getAttributes()))
                .collect(Collectors.toMap(StackResource::getPhysicalId, StackResource::getLogicalId,
                        (first, second) -> first));
    }

    /**
     * One attempt at deleting what this update's replacement displaced, delegated to the
     * provisioner that owns the type.
     */
    public UpdateCleanupResult completeUpdate(StackResource resource, String region) {
        return completeUpdate(resource, region, null);
    }

    /** As {@link #completeUpdate(StackResource, String)}, with the {@link #claimingPeers} of the resource. */
    public UpdateCleanupResult completeUpdate(StackResource resource, String region, Collection<StackResource> peers) {
        forgetUndo(resource);
        refuseCleanup(resource, region);
        Optional<UpdateCleanupResult> refused = refusedOwedDelete(resource, region);
        if (refused.isPresent()) {
            return refused.get();
        }
        return registry.forType(resource.getResourceType())
                .map(owner -> peers == null ? owner.completeUpdate(resource) : owner.completeUpdate(resource, peers))
                .filter(UpdateCleanupResult::applicable)
                .orElseGet(UpdateCleanupResult::notApplicable);
    }

    /** Cleanup owed by an unfinished update while deleting the enclosing stack. */
    public UpdateCleanupResult completeDeleteCleanup(StackResource resource, String region) {
        refuseCleanup(resource, region);
        Optional<UpdateCleanupResult> refused = refusedOwedDelete(resource, region);
        if (refused.isPresent()) {
            return refused.get();
        }
        return registry.forType(resource.getResourceType())
                .map(owner -> owner.completeDeleteCleanup(resource))
                .filter(UpdateCleanupResult::applicable)
                .orElseGet(UpdateCleanupResult::notApplicable);
    }

    private void refuseCleanup(StackResource resource, String region) {
        if (handlers.enforces()) {
            ReplacementCleanup.refuse(resource, (type, physicalId, attributes) ->
                    handlers.refusal(type, Work.DELETE, physicalId, attributes, region));
        }
    }

    /** That what the provisioner's own record owes stays, where the stack operation may not delete it. */
    private Optional<UpdateCleanupResult> refusedOwedDelete(StackResource resource, String region) {
        return handlers.enforces() ? registry.forType(resource.getResourceType())
                .flatMap(owner -> owner.owedDelete(resource))
                .flatMap(owed -> deleteRefusal(owed, region).map(reason -> new UpdateCleanupResult(true, false,
                        owed.getPhysicalId(), UpdateCleanupResult.MAX_ATTEMPTS, reason))) : Optional.empty();
    }

    /**
     * Has the stack take over what the provisioner's own record owes and could not be deleted for {@code reason}, which
     * no later update would find there ({@link UndeletedReplacement#take}).
     */
    public void leaveOwedDelete(StackResource resource, String reason) {
        registry.forType(resource.getResourceType()).ifPresent(owner -> owner.owedDelete(resource).ifPresent(owed -> {
            owner.forgetOwedDelete(resource);
            UndeletedReplacement.leave(resource, owed, reason);
        }));
    }

    /** As {@link #completeDeleteCleanup(StackResource, String)}, with the {@link #claimingPeers} of the resource. */
    public UpdateCleanupResult completeDeleteCleanup(StackResource resource, String region,
                                                     Collection<StackResource> peers) {
        refuseCleanup(resource, region);
        Optional<UpdateCleanupResult> refused = refusedOwedDelete(resource, region);
        if (refused.isPresent()) {
            return refused.get();
        }
        return registry.forType(resource.getResourceType())
                .map(owner -> peers == null ? owner.completeDeleteCleanup(resource)
                        : owner.completeDeleteCleanup(resource, peers))
                .filter(UpdateCleanupResult::applicable)
                .orElseGet(UpdateCleanupResult::notApplicable);
    }

    /** Clears completed replacement cleanup without assuming a stack update committed. */
    public void clearDeleteCleanup(StackResource resource) {
        registry.forType(resource.getResourceType()).ifPresent(owner -> owner.clearDeleteCleanup(resource));
    }

    /**
     * The physical id this update displaced, announced as DELETE_IN_PROGRESS before the stack
     * update closes. Each provisioner decides about {@code UpdateReplacePolicy: Retain} itself:
     * Retain keeps the entity a committed replacement displaced, not the replacement a failed
     * update created.
     */
    public String updateCleanupPhysicalId(StackResource resource) {
        return registry.forType(resource.getResourceType())
                .map(owner -> owner.updateCleanupPhysicalId(resource))
                .orElse(null);
    }

    /**
     * A failed update attempt is kept in place of the previous resource by an opted-in provisioner alone, and where
     * the provisioner was not allowed to undo it.
     */
    public boolean retainsFailedUpdateState(StackResource resource) {
        return CfnHandlerWork.owesUndo(resource) || registry.forType(resource.getResourceType())
                .map(owner -> owner.retainsFailedUpdateState(resource))
                .orElse(false);
    }

    /** Whether the resource may have what undoes its last update, which failed or whose rollback was skipped. */
    public boolean keepsUndo(StackResource resource) {
        return retainsFailedUpdateState(resource) || MovedTags.recorded(resource)
                || registry.forType(resource.getResourceType())
                        .map(owner -> owner.leavesUndoToTheStack(resource)).orElse(false);
    }

    /** Has the next update write all of a resource whose failed update could not be undone. */
    public void oweUndo(StackResource resource) {
        CfnHandlerWork.oweUndo(resource);
    }

    /** Has the resource owe what it did before its last update, which left it as it was or is skipped. */
    public void oweAsBefore(StackResource resource) {
        CfnHandlerWork.oweAsBefore(resource);
    }

    /** Whether only writing the previous properties of the resource undoes its failed update. */
    public boolean owesReplay(StackResource resource) {
        return CfnHandlerWork.owesReplay(resource);
    }

    public boolean requiresUpdateRecovery(StackResource resource) {
        return CfnHandlerWork.owesUndo(resource) || registry.forType(resource.getResourceType())
                .map(owner -> owner.requiresUpdateRecovery(resource))
                .orElse(false);
    }

    /** Whether this update replaced the resource's physical entity, so the stack has cleanup pending. */
    public boolean hasReplacementUpdate(StackResource resource) {
        return registry.forType(resource.getResourceType())
                .map(owner -> owner.hasReplacementUpdate(resource))
                .orElse(false);
    }

    /** Whether the owner of a type says it takes its parent's physical id; see the provisioner hook. */
    public boolean takesParentPhysicalId(String resourceType) {
        return registry.forType(resourceType)
                .map(owner -> owner.takesParentPhysicalId(resourceType))
                .orElse(false);
    }

    /** Whether the owner of a type says a prefix of its id can name its parent; see the provisioner hook. */
    public boolean idPrefixCanNameParent(String resourceType) {
        return registry.forType(resourceType)
                .map(owner -> owner.idPrefixCanNameParent(resourceType))
                .orElse(true);
    }

    /** Drops the cleanup bookkeeping this update left on the resource. */
    public void clearUpdate(StackResource resource) {
        registry.forType(resource.getResourceType())
                .ifPresent(owner -> owner.clearUpdate(resource));
    }

    /** Drops what undoes the last update of the resource, which is done ({@link CfnResourceProvisioner#forgetUndo}). */
    public void forgetUndo(StackResource resource) {
        CfnHandlerWork.done(resource);
        registry.forType(resource.getResourceType()).ifPresent(owner -> owner.forgetUndo(resource));
    }

    /** Ends the resource's part of an update that another one failed ({@link CfnResourceProvisioner#oweReplaced}). */
    public void oweReplaced(StackResource resource) {
        forgetUndo(resource);
        registry.forType(resource.getResourceType()).ifPresent(owner -> owner.oweReplaced(resource));
    }

    /**
     * Puts the physical entity back to its pre-update configuration when a later resource fails
     * the stack update, delegated to the provisioner that owns the type.
     */
    public boolean rollbackUpdate(StackResource resource) {
        return rollbackUpdate(resource, null, event -> {});
    }

    /**
     * The same, for a stack operation in {@code region}: it needs what the update needed ({@link CfnHandlerWork}).
     * Deleting the replacement the update made needs what a delete does. One that is refused leaves the replacement
     * standing, reported {@code DELETE_FAILED} and owed to the next cleanup, with the resource put back: CloudFormation
     * removes new resources once the rollback is complete, so that failing to does not fail it. A replacement that
     * somebody removed and made again under its name since stays too, reported {@code DELETE_SKIPPED}.
     *
     * @return whether the update is undone: not where the resource owes that and its provisioner had no record of it
     * @throws AwsException {@code AccessDenied} when undoing the update is not allowed
     */
    public boolean rollbackUpdate(StackResource resource, String region, Consumer<StackEvent> progress) {
        return rollbackUpdate(resource, region, progress, null);
    }

    /** As above, with the {@link #claimingPeers} of the resource. */
    public boolean rollbackUpdate(StackResource resource, String region, Consumer<StackEvent> progress,
                                  Collection<StackResource> peers) {
        return undoUpdate(resource, region, progress, owner -> peers == null
                ? owner.rollbackUpdate(resource, progress) : owner.rollbackUpdate(resource, progress, peers));
    }

    /** Whether the undo needs {@code previousProperties} of the method below. */
    public boolean undoTakesPreviousProperties(StackResource resource) {
        return registry.forType(resource.getResourceType())
                .filter(owner -> owner.undoTakesPreviousProperties(resource)).isPresent();
    }

    /** As above, with what the previous template gives the resource, for {@code ctx} to resolve. */
    public boolean rollbackUpdate(StackResource resource, Consumer<StackEvent> progress, JsonNode previousProperties,
                                  ProvisionContext ctx) {
        return undoUpdate(resource, ctx.region(), progress,
                owner -> owner.rollbackUpdate(resource, previousProperties, ctx));
    }

    private boolean undoUpdate(StackResource resource, String region, Consumer<StackEvent> progress,
                               Predicate<CfnResourceProvisioner> undo) {
        CfnResourceProvisioner owner = registry.forType(resource.getResourceType()).orElse(null);
        if (owner == null) {
            return false;
        }
        if (!new CfnHandlerWork(access, handlers, owner, true).requireUndo(resource, region)) {
            return true;
        }
        String replacement = ReplacementCleanup.rollbackDeletes(resource);
        boolean remade = false;
        Optional<String> refused = Optional.empty();
        if (replacement != null) {
            try {
                remade = ReplacementCleanup.remade(resource, replacement, identities).isPresent();
            } catch (IllegalStateException unreadable) {
                refused = Optional.of(unreadable.getMessage());
            }
            if (!remade && refused.isEmpty() && handlers.enforces()) {
                refused = handlers.refusal(resource.getResourceType(), Work.DELETE, replacement,
                        replacement.equals(resource.getPhysicalId()) ? resource.getAttributes()
                                : ReplacementCleanup.owedAttributes(resource, replacement), region);
            }
            if (remade || refused.isPresent()) {
                ReplacementCleanup.keepReplacement(resource);
            }
        }
        UndeletedReplacement.refuse(resource, handlers.enforces()
                ? owner.undoDeletes(resource).flatMap(made -> deleteRefusal(made, region)) : Optional.empty());
        ChangedMembers.leaveTheRest(resource, owner);
        String physicalId = resource.getPhysicalId();
        Map<String, String> attributes = SettledValues.without(resource);
        BooleanSupplier rollback = () -> {
            boolean done = SystemTags.during(CfnStackTags.ownKeys(resource.getResourceType()), () -> undo.test(owner));
            // A provisioner with a record of its own does not look for one that an earlier rollback could not delete.
            return ReplacementCleanup.retriesDelete(resource)
                    ? ReplacementCleanup.rollback(resource, owner::delete) : done;
        };
        boolean rolledBack;
        try {
            rolledBack = CfnRollback.keepingRecords(resource, rollback);
        } catch (RuntimeException failure) {
            String undeleted = ReplacementCleanup.undeletedByRollback(resource);
            if (undeleted == null) {
                throw failure;
            }
            // CloudFormation deletes new resources once the stack is rolled back, so one that stays does not undo that.
            ProvisionContext.report(progress, undeleted, "DELETE_FAILED",
                    Objects.requireNonNullElse(failure.getMessage(), failure.getClass().getSimpleName()));
            ReplacementCleanup.keepReplacement(resource);
            try {
                rolledBack = CfnRollback.keepingRecords(resource, rollback);
            } catch (RuntimeException notRestored) {
                // What stays can be in the way of the prior resource, so a continued rollback deletes it first.
                ReplacementCleanup.retryDelete(resource, undeleted);
                throw notRestored;
            }
        }
        if (rolledBack && CfnHandlerWork.owesUndo(resource) && Objects.equals(physicalId, resource.getPhysicalId())
                && attributes.equals(SettledValues.without(resource))) {
            // An undo ends the record it was done from. Where there was none, the failed update is still in place.
            rolledBack = false;
        }
        if (refused.isPresent()) {
            ProvisionContext.report(progress, replacement, "DELETE_FAILED", refused.get());
        }
        if (remade) {
            leaveRemade(resource).forEach((left, reason) ->
                    ProvisionContext.report(progress, left, "DELETE_SKIPPED", reason));
        }
        if (rolledBack) {
            CfnHandlerWork.endOwedUndo(resource);
        }
        return rolledBack;
    }

    public boolean rollsBackByPreviousProperties(StackResource previous) {
        return !isStub(previous.getPhysicalId(), previous.getAttributes())
                && registry.forType(previous.getResourceType()).isPresent()
                && CfnRollbackPolicy.replays(previous.getResourceType());
    }

    /**
     * Carries ownership discovered by a failed update, and the snapshot of an undo it could not
     * complete, onto the last known-good resource metadata that CloudFormation restores. Only
     * additive tracking belongs here; normal attempted attributes must not overwrite the committed
     * resource state.
     */
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        // Any provisioner using ReplacementCleanup: an entity the failed attempt created and could
        // not remove is owed to the next cleanup, which runs on the restored resource.
        ReplacementCleanup.mergeDisplaced(previous, attempted);
        if (!Objects.equals(previous.getResourceType(), attempted.getResourceType())) {
            return;
        }
        // Provisioners that track their own generated sub-resources (ApiGatewayV2's Api body
        // routes, integrations and authorizers) carry that tracking forward themselves.
        CfnHandlerWork.carry(previous, attempted, () -> registry.forType(previous.getResourceType())
                .ifPresent(owner -> owner.mergeFailedUpdateResourceTracking(previous, attempted)));
    }
}
