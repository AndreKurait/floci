package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.batch.BatchService;
import io.floci.aws.services.cloudformation.CfnCreateOnlyProperties;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * CloudFormation provisioning for Batch: {@code AWS::Batch::ComputeEnvironment},
 * {@code AWS::Batch::JobQueue} and {@code AWS::Batch::JobDefinition}. Extracted from
 * the former CloudFormation monolith.
 *
 * <p>The template property names are PascalCase and {@link BatchService} speaks the wire
 * shape's camelCase, so every arm builds a request node rather than passing properties
 * through.
 */
@ApplicationScoped
public class BatchCfnProvisioner implements CfnResourceProvisioner {

    private static final int NAME_MAX_LENGTH = 128;
    private static final int PRIORITY_MIN = 0;
    private static final int PRIORITY_MAX = 1000;

    private static final String COMPUTE_ENVIRONMENT = "AWS::Batch::ComputeEnvironment";
    private static final String COMPUTE_RESOURCES = "ComputeResources";
    private static final String REPLACES = "ReplaceComputeEnvironment";
    private static final String CAPACITY_TAGS = "CapacityTags";
    private static final String LATEST_IMAGE = "UpdateToLatestImageVersion";
    private static final String SET_CAPACITY_TAGS = "batch:SetCapacityTags";
    private static final String CREATE_COMPUTE_ENVIRONMENT = "batch:CreateComputeEnvironment";
    private static final String UPDATE_COMPUTE_ENVIRONMENT = "batch:UpdateComputeEnvironment";

    /**
     * The members of {@code ComputeResources} that "can't be changed without replacing the compute environment" unless
     * {@code ReplaceComputeEnvironment} is false. AWS's list, on the page of the resource type, has {@code MaxvCpus}
     * and {@code MinvCpus} too, but a change of those replaces no instance, and the page of {@code ComputeResources}
     * says "No interruption" of both, so they are changed in place.
     */
    private static final List<String> INSTANCE_SETTINGS = List.of("AllocationStrategy", "BidPercentage",
            "Ec2Configuration", "Ec2KeyPair", "ImageId", "InstanceRole", "InstanceTypes", "LaunchTemplate",
            "PlacementGroup", "SecurityGroupIds", "Subnets", "Tags", "Type", LATEST_IMAGE);

    // What an in-place update of a compute environment can change, and so what its rollback restores.
    private static final String[] COMPUTE_ENVIRONMENT_UPDATABLE = {
        "state", "serviceRole", "computeResources", "context", "unmanagedvCpus", "updatePolicy",
        "ecsSettings", "eksConfiguration"};

    // Held rather than injected: AGENTS.md has a provisioner inject only the service it wraps, and
    // the snapshot below needs nothing the configured mapper adds.
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final BatchService batchService;
    private final CfnResourceAccess access;

    @Inject
    public BatchCfnProvisioner(BatchService batchService, CfnResourceAccess access) {
        this.batchService = batchService;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(COMPUTE_ENVIRONMENT,
                "AWS::Batch::JobQueue",
                "AWS::Batch::JobDefinition");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(CfnRollback.BATCH_UPDATE_SNAPSHOT_ATTR);
        // Taken before the arms run: they overwrite the recorded name, and the prior-entity check
        // reads it, so a decision made afterwards would compare the new name against itself.
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        switch (r.getResourceType()) {
            case "AWS::Batch::ComputeEnvironment" -> provisionComputeEnvironment(r, props, ctx, attributesBefore);
            case "AWS::Batch::JobQueue" -> provisionJobQueue(r, props, ctx, attributesBefore);
            case "AWS::Batch::JobDefinition" -> provisionJobDefinition(r, props, ctx, attributesBefore);
            default -> throw new IllegalStateException(
                    "BatchCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    /**
     * "Specifies whether the compute environment is replaced if an update is made that requires replacing the
     * instances in the compute environment. The default value is true." Fargate ones "are always updated without
     * interruption", but "if you switch between EC2 and FARGATE, CloudFormation will create a new compute environment".
     */
    @Override
    public Map<String, CfnReplacement> conditionalReplacements(String resourceType, JsonNode priorProperties,
                                                               JsonNode properties) {
        Map<String, CfnReplacement> replacements = new HashMap<>();
        JsonNode before = priorProperties.path(COMPUTE_RESOURCES);
        JsonNode after = properties.path(COMPUTE_RESOURCES);
        if (!COMPUTE_ENVIRONMENT.equals(resourceType) || !before.isObject() || !after.isObject()) {
            return replacements;
        }
        boolean fargate = isFargate(after);
        if (fargate != isFargate(before)) {
            replacements.put(COMPUTE_RESOURCES + "/Type", CfnReplacement.ALWAYS);
        } else if (!fargate) {
            JsonNode replaces = properties.path(REPLACES);
            CfnReplacement instances = replaces.isObject() ? CfnReplacement.CONDITIONAL
                    : JsonNodes.asBoolean(replaces, true) ? CfnReplacement.ALWAYS : CfnReplacement.NEVER;
            INSTANCE_SETTINGS.stream()
                    .filter(name -> !LATEST_IMAGE.equals(name) || takesLatestImage(before) != takesLatestImage(after))
                    .forEach(name -> replacements.put(COMPUTE_RESOURCES + "/" + name, instances));
        }
        return replacements;
    }

    private static boolean isFargate(JsonNode computeResources) {
        return JsonNodes.asText(computeResources.path("Type"), "").toUpperCase(Locale.ROOT).startsWith("FARGATE");
    }

    /** "The default value is false", so a template that starts or stops saying so changes nothing. */
    private static boolean takesLatestImage(JsonNode computeResources) {
        return JsonNodes.asBoolean(computeResources.path(LATEST_IMAGE), false);
    }

    /** Whether the update gives the environment another value of what only a new one can have. */
    private boolean replacesComputeEnvironment(JsonNode props, ProvisionContext ctx) {
        if (!ctx.isUpdate()) {
            return false;
        }
        if (ctx.changes(COMPUTE_ENVIRONMENT, props).requiresReplacement()) {
            return true;
        }
        if (ctx.priorProperties() == null
                || !ctx.valueChanges(COMPUTE_ENVIRONMENT, props).contains(COMPUTE_RESOURCES)) {
            return false;
        }
        ObjectNode before = instanceSettings(ctx.priorProperties(), ctx.replacementEngine());
        ObjectNode after = instanceSettings(props, ctx.engine());
        return conditionalReplacements(COMPUTE_ENVIRONMENT, before, after).entrySet().stream()
                .anyMatch(member -> member.getValue() != CfnReplacement.NEVER
                        && CfnCreateOnlyProperties.createOnlyPointerChanged(member.getKey(), before, after));
    }

    /** What decides whether the instances are replaced, resolved and in the types of the resource schema. */
    private static ObjectNode instanceSettings(JsonNode props, CloudFormationTemplateEngine engine) {
        ObjectNode settings = JsonNodeFactory.instance.objectNode();
        for (String name : List.of(COMPUTE_RESOURCES, REPLACES)) {
            JsonNode value = props.hasNonNull(name) ? engine.resolveNodeOmittingNoValue(props.get(name)) : null;
            if (value != null && !value.isNull() && !value.isMissingNode()) {
                settings.set(name, value);
            }
        }
        return (ObjectNode) CfnPropertyCoercion.coerce(COMPUTE_ENVIRONMENT, settings);
    }

    /**
     * Whether this update replaced the physical entity, so the displaced one is still owed a
     * delete once the update commits. Without these four hooks a renamed compute environment or
     * job queue stayed live in Batch forever: the engine was never told a replacement happened.
     */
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
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public boolean leavesUndoToTheStack(StackResource resource) {
        return "AWS::Batch::JobQueue".equals(resource.getResourceType())
                && resource.getAttributes().containsKey(CfnRollback.BATCH_UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.BATCH_UPDATE_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * Undoes a Batch update when a later resource fails the same stack update. A replacement is
     * undone through the cleanup record, which points the resource back at the prior entity and
     * deletes the one this update created. Otherwise the update was in place, and the resource is
     * given back what the snapshot taken before the mutating call has.
     *
     * <p>The snapshot is spent only once the restore succeeded: a restore that throws leaves it in
     * place for the next attempt rather than reporting a rollback that never happened. A resource
     * this update never touched carries no snapshot and answers false, so the engine keeps
     * reporting honestly instead of claiming a rollback it did not perform.
     *
     * <p>A compute environment is given back what it had directly: UpdateComputeEnvironment has no way to take away a
     * setting that only the failed update gave it, such as a {@code serviceRole} or {@code unmanagedvCpus}. The page of
     * the action does not say whether such a setting stays when CloudFormation rolls back.
     *
     * <p>A job queue is put back by the update call: {@code updateJobQueue} assigns
     * {@code computeEnvironmentOrder}, {@code jobStateTimeLimitActions} and
     * {@code serviceEnvironmentOrder} wholesale rather than merging them, and {@code state} and
     * {@code priority} are always present, so that restore is exact. A scheduling policy cannot
     * be added to a queue that had none, so an update never changes it from absent.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        String raw = resource.getAttributes().get(CfnRollback.BATCH_UPDATE_SNAPSHOT_ATTR);
        if (raw == null || raw.isBlank()) {
            return false;
        }
        JsonNode snapshot;
        try {
            snapshot = MAPPER.readTree(raw);
        } catch (JacksonException unreadableSnapshot) {
            throw new IllegalStateException("Could not read the Batch update snapshot for "
                    + resource.getLogicalId(), unreadableSnapshot);
        }
        restoreSnapshot(resource, snapshot);
        resource.getAttributes().remove(CfnRollback.BATCH_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    private void restoreSnapshot(StackResource resource, JsonNode snapshot) {
        String priorId = JsonNodes.asText(snapshot.path("physicalId"), null);
        switch (JsonNodes.asText(snapshot.path("type"), "")) {
            case "AWS::Batch::ComputeEnvironment" -> batchService.restoreComputeEnvironment(priorId, snapshot);
            case "AWS::Batch::JobQueue" -> {
                ObjectNode update = JsonNodeFactory.instance.objectNode();
                update.put("jobQueue", priorId);
                copySnapshotted(update, snapshot, "state", "priority", "computeEnvironmentOrder",
                        "schedulingPolicyArn");
                // describe leaves an empty list out, so an absent one is restored as empty: the failed
                // update may have added entries, and the service replaces a list it is sent wholesale.
                for (String list : new String[] {"jobStateTimeLimitActions", "serviceEnvironmentOrder"}) {
                    update.set(list, snapshot.has(list) ? snapshot.get(list) : JsonNodeFactory.instance.arrayNode());
                }
                batchService.updateJobQueue(update);
                MovedTags.restore(resource, this::tagCalls);
            }
            case "AWS::Batch::JobDefinition" -> {
                // The update kept the prior revision ACTIVE, so rolling back is deregistering the
                // revision it registered and naming the prior one again.
                String registered = resource.getPhysicalId();
                if (registered != null && !registered.equals(priorId)) {
                    batchService.teardownJobDefinition(registered);
                }
                resource.setPhysicalId(priorId);
                resource.getAttributes().put("Arn", priorId);
                resource.getAttributes().put("JobDefinitionArn", priorId);
            }
            default -> throw new IllegalStateException(
                    "Unreadable Batch update snapshot on " + resource.getLogicalId());
        }
    }

    private static void copySnapshotted(ObjectNode into, JsonNode snapshot, String... fields) {
        for (String field : fields) {
            if (snapshot.has(field) && !snapshot.get(field).isNull()) {
                into.set(field, snapshot.get(field));
            }
        }
    }

    /**
     * Records what the entity looks like now, before the update call about to change it. The
     * describe is the only source: the template holds the desired state, not the current one.
     *
     * <p>Best effort by design. An entity the describe cannot find leaves no snapshot, and
     * {@code rollbackUpdate} then answers false rather than restoring a guess, which is the honest
     * answer: the engine reports the resource as not rolled back instead of claiming a restore
     * that never had anything to restore from. Failing the update here would be worse, since it
     * would break a working update over missing rollback insurance.
     */
    private void snapshotBeforeUpdate(StackResource r, String type, String physicalId,
                                      String requestKey, Function<ObjectNode, ObjectNode> describe,
                                      String... fields) {
        ObjectNode req = JsonNodeFactory.instance.objectNode();
        req.putArray(requestKey).add(physicalId);
        ObjectNode described = describe.apply(req);
        if (described == null) {
            return;
        }
        JsonNode found = described.path(requestKey);
        if (found.isEmpty()) {
            return;
        }
        JsonNode current = found.get(0);
        ObjectNode snapshot = JsonNodeFactory.instance.objectNode();
        snapshot.put("type", type);
        snapshot.put("physicalId", physicalId);
        copySnapshotted(snapshot, current, fields);
        r.getAttributes().put(CfnRollback.BATCH_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    /**
     * Batch refuses to delete a running entity, exactly as AWS does: DeleteJobQueue rejects an
     * {@code ENABLED} queue and DeleteComputeEnvironment rejects one that is not {@code DISABLED}
     * or is still referenced by a queue. So each delete disables first, which is what the real
     * resource handlers do. CloudFormation already tears down in reverse dependency order, so a
     * queue is gone before the environment it points at.
     *
     * <p>Deliberately no {@code CfnDeletes.safeDelete} here, and it is the API that rules it out
     * rather than a gap in {@link BatchService}. Batch declares exactly two errors on
     * DeleteComputeEnvironment, DeleteJobQueue and DeregisterJobDefinition, {@code ClientException}
     * (400) and {@code ServerException} (500); there is no not-found code in the service model to
     * name, so there is none to tolerate. {@code safeDelete} takes the specific already-gone code
     * on purpose, and passing {@code ClientException} would be the catch-all AGENTS.md rules out:
     * a real refusal such as "Cannot delete compute environment still associated with a job queue"
     * would be swallowed into a green stack delete instead of failing it. Giving Batch a
     * Floci-only not-found code to satisfy the pattern would put a code on the wire that AWS never
     * sends.
     *
     * <p>Already-gone is handled by looking first instead, which is also what keeps the disable
     * step from throwing on a resource someone removed out of band. {@code EcsCfnProvisioner} does
     * tolerate a blanket {@code ClientException} for its task-definition arm, so the divergence
     * here is deliberate rather than an oversight.
     *
     * <p>The look-up, the disable and the delete run under one hold of the service lock
     * ({@code BatchService.teardown*}), so a resource removed out of band between them counts as
     * gone rather than failing the disable, and a queue attached in between is still refused.
     */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        switch (resourceType) {
            case "AWS::Batch::ComputeEnvironment" -> batchService.teardownComputeEnvironment(physicalId);
            case "AWS::Batch::JobQueue" -> batchService.teardownJobQueue(physicalId);
            case "AWS::Batch::JobDefinition" -> batchService.teardownJobDefinition(physicalId);
            default -> {
                // no other type reaches this provisioner
            }
        }
    }

    private void provisionComputeEnvironment(StackResource r, JsonNode props, ProvisionContext ctx,
                                             Map<String, String> attributesBefore) {
        String name = stableName(r, ctx, props, "ComputeEnvironmentName");
        boolean replaces = replacesComputeEnvironment(props, ctx);
        if (replaces) {
            name = replacementName(r, ctx, props, "ComputeEnvironmentName");
        }
        require("AWS::Batch::ComputeEnvironment", "Type", ctx.resolveOptional(props, "Type"));

        String arn;
        if (reusesPriorEntity(r, ctx, name, "ComputeEnvironmentName")) {
            // UpdateComputeEnvironment is the schema's update handler and takes these members;
            // ComputeEnvironmentName, Type and Tags (and the cluster and namespace of
            // EksConfiguration) are createOnly, so a change to those is a replacement the engine
            // drives, not something to push through here.
            snapshotBeforeUpdate(r, "AWS::Batch::ComputeEnvironment", ctx.priorPhysicalId(),
                    "computeEnvironments", req -> batchService.describeComputeEnvironments(req),
                    COMPUTE_ENVIRONMENT_UPDATABLE);
            ObjectNode update = JsonNodeFactory.instance.objectNode();
            update.put("computeEnvironment", ctx.priorPhysicalId());
            putResolvedText(update, "state", props, "State", ctx);
            putResolvedText(update, "serviceRole", props, "ServiceRole", ctx);
            putComputeResources(update, props, ctx);
            putComputeEnvironmentSettings(update, props, ctx);
            putResolvedStructure(update, "updatePolicy", props, "UpdatePolicy", ctx);
            requireNewCapacityTags(r, props, ctx);
            batchService.updateComputeEnvironment(update);
            arn = ctx.priorPhysicalId();
        } else {
            ObjectNode req = JsonNodeFactory.instance.objectNode();
            req.put("computeEnvironmentName", name);
            putResolvedText(req, "type", props, "Type", ctx);
            putResolvedText(req, "state", props, "State", ctx);
            putResolvedText(req, "serviceRole", props, "ServiceRole", ctx);
            putComputeResources(req, props, ctx);
            putComputeEnvironmentSettings(req, props, ctx);
            putTags(req, props, ctx);
            ctx.requireCreate(r, props, replaces);
            if (req.path("computeResources").has("capacityTags")) {
                access.requireAction(SET_CAPACITY_TAGS, CREATE_COMPUTE_ENVIRONMENT, req, ctx.region());
            }
            arn = JsonNodes.asText(batchService.createComputeEnvironment(req, ctx.region())
                    .path("computeEnvironmentArn"));
            setUpdatePolicyAfterCreate(r, arn, props, ctx);
        }
        r.setPhysicalId(arn);
        r.getAttributes().put("Arn", arn);
        r.getAttributes().put("ComputeEnvironmentArn", arn);
        r.getAttributes().put("ComputeEnvironmentName", name);
        // An in-place update kept the prior ARN, so this records nothing; a rename minted a new
        // one, and the environment it displaced is owed a delete once the update commits.
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    private void putComputeResources(ObjectNode req, JsonNode props, ProvisionContext ctx) {
        JsonNode resources = instanceSettings(props, ctx.engine()).path(COMPUTE_RESOURCES);
        if (resources.isObject()) {
            req.set("computeResources", BatchCfnKeys.camelCased(resources));
        }
    }

    /**
     * Requires what giving the instances other tags needs: AWS checks {@code batch:SetCapacityTags} "whenever a
     * CreateComputeEnvironment or UpdateComputeEnvironment request includes capacityTags". The rollback gives the
     * former ones back, and asks for that.
     */
    private static void requireNewCapacityTags(StackResource r, JsonNode props, ProvisionContext ctx) {
        if (ctx.leaves(COMPUTE_ENVIRONMENT, props, COMPUTE_RESOURCES)) {
            return;
        }
        JsonNode after = capacityTags(props, ctx.engine());
        JsonNode before = ctx.priorProperties() == null ? null : capacityTags(ctx.priorProperties(), ctx.priorEngine());
        if (after.isObject() && !after.equals(before)) {
            ctx.requireUpdateCall(r, UPDATE_COMPUTE_ENVIRONMENT, taggingInstances(ctx.priorPhysicalId(), after));
            ctx.undoneBy(r, UPDATE_COMPUTE_ENVIRONMENT, taggingInstances(ctx.priorPhysicalId(),
                    before != null && before.isObject() ? before : JsonNodeFactory.instance.objectNode()));
        }
    }

    private static JsonNode capacityTags(JsonNode props, CloudFormationTemplateEngine engine) {
        return instanceSettings(props, engine).path(COMPUTE_RESOURCES).path(CAPACITY_TAGS);
    }

    private static ObjectNode taggingInstances(String environment, JsonNode tags) {
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("computeEnvironment", environment);
        request.putObject("computeResources").set("capacityTags", tags);
        return request;
    }

    /** The settings CreateComputeEnvironment and UpdateComputeEnvironment both take, under the API's names. */
    private void putComputeEnvironmentSettings(ObjectNode req, JsonNode props, ProvisionContext ctx) {
        putResolvedText(req, "context", props, "Context", ctx);
        putResolvedScalar(req, "unmanagedvCpus", props, "UnmanagedvCpus", ctx);
        putResolvedStructure(req, "ecsSettings", props, "EcsSettings", ctx);
        putResolvedStructure(req, "eksConfiguration", props, "EksConfiguration", ctx);
    }

    /**
     * CreateComputeEnvironment has no update policy, so the one a template declares is set by an
     * update straight after the create. An environment whose policy the service refuses is torn
     * down again, so the failed create leaves nothing behind.
     */
    private void setUpdatePolicyAfterCreate(StackResource r, String arn, JsonNode props, ProvisionContext ctx) {
        ObjectNode update = JsonNodeFactory.instance.objectNode();
        putResolvedStructure(update, "updatePolicy", props, "UpdatePolicy", ctx);
        if (update.isEmpty()) {
            return;
        }
        update.put("computeEnvironment", arn);
        try {
            batchService.updateComputeEnvironment(update);
        } catch (RuntimeException refused) {
            CfnRollback.removeCreated(r, ctx, arn, refused, () -> batchService.teardownComputeEnvironment(arn));
            throw refused;
        }
    }

    private void provisionJobQueue(StackResource r, JsonNode props, ProvisionContext ctx,
                                   Map<String, String> attributesBefore) {
        String name = stableName(r, ctx, props, "JobQueueName");
        if (ctx.isUpdate() && ctx.changes("AWS::Batch::JobQueue", props).requiresReplacement()) {
            name = replacementName(r, ctx, props, "JobQueueName");
        }
        String priority = ctx.resolveOptional(props, "Priority");
        require("AWS::Batch::JobQueue", "Priority", priority);
        int priorityValue = requireInt("AWS::Batch::JobQueue", "Priority", priority);

        String arn;
        if (reusesPriorEntity(r, ctx, name, "JobQueueName")) {
            // UpdateJobQueue is the schema's update handler; JobQueueName and JobQueueType are
            // createOnly, so only the rest are pushed through. The scheduling policy and the two
            // lists are sent when the template declares them: a dropped one is left as it is.
            snapshotBeforeUpdate(r, "AWS::Batch::JobQueue", ctx.priorPhysicalId(),
                    "jobQueues", req -> batchService.describeJobQueues(req),
                    "state", "priority", "computeEnvironmentOrder", "schedulingPolicyArn",
                    "jobStateTimeLimitActions", "serviceEnvironmentOrder");
            ObjectNode update = JsonNodeFactory.instance.objectNode();
            update.put("jobQueue", ctx.priorPhysicalId());
            putResolvedText(update, "state", props, "State", ctx);
            update.put("priority", priorityValue);
            update.set("computeEnvironmentOrder", computeEnvironmentOrder(props, ctx));
            putJobQueueSettings(update, props, ctx);
            if (!ctx.changesTagsAlone(r)) {
                batchService.updateJobQueue(update);
            }
            arn = ctx.priorPhysicalId();
            // Tags are tag-updatable on a job queue (unlike a compute environment, where they are
            // createOnly), so a declared set is driven to the template's through the tag actions.
            MovedTags.move(r, props, ctx, arn, this::tagCalls);
        } else {
            ObjectNode req = JsonNodeFactory.instance.objectNode();
            req.put("jobQueueName", name);
            req.put("priority", priorityValue);
            putResolvedText(req, "state", props, "State", ctx);
            putResolvedText(req, "jobQueueType", props, "JobQueueType", ctx);
            req.set("computeEnvironmentOrder", computeEnvironmentOrder(props, ctx));
            putJobQueueSettings(req, props, ctx);
            putTags(req, props, ctx);
            ctx.requireCreate(r, props);
            arn = JsonNodes.asText(batchService.createJobQueue(req, ctx.region()).path("jobQueueArn"));
        }
        r.setPhysicalId(arn);
        r.getAttributes().put("Arn", arn);
        r.getAttributes().put("JobQueueArn", arn);
        r.getAttributes().put("JobQueueName", name);
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    private void provisionJobDefinition(StackResource r, JsonNode props, ProvisionContext ctx,
                                        Map<String, String> attributesBefore) {
        // No update branch: RegisterJobDefinition on an existing name records a new revision,
        // which is how AWS updates a job definition. Only the name has to stay steady.
        String name = stableName(r, ctx, props, "JobDefinitionName");
        // Decided before the register call overwrites the recorded name below.
        boolean sameDefinition = reusesPriorEntity(r, ctx, name, "JobDefinitionName");
        String type = ctx.resolveOptional(props, "Type");
        require("AWS::Batch::JobDefinition", "Type", type);

        ObjectNode req = JsonNodeFactory.instance.objectNode();
        req.put("jobDefinitionName", name);
        req.put("type", type);
        putResolvedArray(req, "platformCapabilities", props, "PlatformCapabilities", ctx);
        if (props != null && props.has("ContainerProperties")) {
            req.set("containerProperties",
                    containerProperties(ctx.engine().resolveNode(props.get("ContainerProperties"))));
        }
        if (props != null && props.hasNonNull("NodeProperties")) {
            req.set("nodeProperties", nodeProperties(ctx.engine().resolveNode(props.get("NodeProperties"))));
        }
        putResolvedStructure(req, "ecsProperties", props, "EcsProperties", ctx);
        putResolvedStructure(req, "eksProperties", props, "EksProperties", ctx);
        putResolvedStructure(req, "consumableResourceProperties", props, "ConsumableResourceProperties", ctx);
        putResolvedScalar(req, "schedulingPriority", props, "SchedulingPriority", ctx);
        putResolvedScalar(req, "propagateTags", props, "PropagateTags", ctx);
        putStringMapFromObject(req, "parameters", props, "Parameters", ctx);
        if (props != null && props.has("RetryStrategy")) {
            req.set("retryStrategy", retryStrategy(ctx.engine().resolveNode(props.get("RetryStrategy"))));
        }
        if (props != null && props.has("Timeout")) {
            ObjectNode timeout = JsonNodeFactory.instance.objectNode();
            JsonNode resolved = ctx.engine().resolveNode(props.get("Timeout"));
            if (resolved.has("AttemptDurationSeconds")) {
                timeout.set("attemptDurationSeconds", resolved.get("AttemptDurationSeconds"));
            }
            req.set("timeout", timeout);
        }
        putTags(req, props, ctx);

        String priorArn = ctx.isUpdate() ? ctx.priorPhysicalId() : null;
        ctx.requireCreate(r, props);
        ObjectNode response = batchService.registerJobDefinition(req, ctx.region());
        String arn = JsonNodes.asText(response.path("jobDefinitionArn"));
        r.setPhysicalId(arn);
        r.getAttributes().put("Arn", arn);
        r.getAttributes().put("JobDefinitionArn", arn);
        r.getAttributes().put("JobDefinitionName", name);

        if (sameDefinition && keepsPriorRevision(props, ctx)) {
            // Recording the prior revision as displaced would have the cleanup deregister it.
            // Rolling the update back is the snapshot's job: deregister the revision this update
            // registered and name the prior one again.
            ObjectNode snapshot = JsonNodeFactory.instance.objectNode();
            snapshot.put("type", "AWS::Batch::JobDefinition");
            snapshot.put("physicalId", priorArn);
            r.getAttributes().put(CfnRollback.BATCH_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
            return;
        }
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    /**
     * Whether the template keeps the prior revision active after a new one is created. {@code SkipDeregisterOnUpdate}
     * is false by default, so that a template that says nothing has it deregistered once the update commits.
     *
     * @see <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-batch-jobdefinition-resourceretentionpolicy.html">ResourceRetentionPolicy</a>
     */
    private boolean keepsPriorRevision(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.hasNonNull("ResourceRetentionPolicy")) {
            return false;
        }
        JsonNode skip = ctx.engine().resolveNode(props.get("ResourceRetentionPolicy")).path("SkipDeregisterOnUpdate");
        return JsonNodes.asBoolean(skip, false);
    }

    /** The schema's required properties fail the resource with the repo's ValidationError wording. */
    private static void require(String type, String property, String value) {
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", type + " requires " + property, 400);
        }
    }

    /**
     * A template value the schema types as a bounded integer. Template properties arrive as text,
     * so a non-numeric one reached {@code Integer.parseInt} and left as an uncaught
     * NumberFormatException, which the stack reported as a 500 rather than the failed validation
     * it is. The bounds are the registry schema's own: AWS::Batch::JobQueue Priority is
     * {@code integer, minimum 0, maximum 1000}.
     */
    private static int requireInt(String type, String property, String value) {
        int parsed;
        try {
            parsed = Integer.parseInt(value.trim());
        } catch (NumberFormatException notAnInteger) {
            throw new AwsException("ValidationError",
                    type + " " + property + " must be an integer, but was '" + value + "'", 400);
        }
        if (parsed < PRIORITY_MIN || parsed > PRIORITY_MAX) {
            throw new AwsException("ValidationError", type + " " + property + " must be between "
                    + PRIORITY_MIN + " and " + PRIORITY_MAX + ", but was " + parsed, 400);
        }
        return parsed;
    }

    /**
     * The name to use this time round: the template's, else the one this resource already has,
     * and only failing both a freshly generated one.
     *
     * <p>{@code ctx.stablePhysicalName} does not fit these types. It falls back to the prior
     * physical id, and for Batch that id is an ARN rather than the name, so it would feed an ARN
     * back in as a name. The prior name comes from the attribute recorded at create time instead,
     * the way SqsCfnProvisioner reads QueueName beside the queue URL. Without this, an unnamed
     * resource got a fresh random name on every UpdateStack, creating a second entity and
     * orphaning the first.
     */
    private String stableName(StackResource r, ProvisionContext ctx, JsonNode props, String nameKey) {
        // For all three types the template property and the recorded attribute share a name.
        String explicit = ctx.resolveOptional(props, nameKey);
        if (explicit != null && !explicit.isBlank()) {
            return explicit;
        }
        String prior = priorName(r, ctx, nameKey);
        if (prior != null && !prior.isBlank()) {
            return prior;
        }
        return ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX_LENGTH, false);
    }

    /**
     * The name of the entity that takes the place of the one this resource had: the template's, which must be another
     * than that one's, or a new one where it has none.
     */
    private String replacementName(StackResource r, ProvisionContext ctx, JsonNode props, String nameKey) {
        String explicit = ctx.resolveOptional(props, nameKey);
        if (explicit == null || explicit.isBlank()) {
            return ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX_LENGTH, false);
        }
        if (reusesPriorEntity(r, ctx, explicit, nameKey)) {
            throw CfnExceptions.customNamedReplacement(explicit);
        }
        return explicit;
    }

    /**
     * Whether {@code name} is the entity this resource already had, so it must be updated rather
     * than created. {@code ctx.reusesPriorEntity} compares against the physical id, which is the
     * ARN here, so the comparison is made against the recorded name instead. A replacing update
     * arrives with a prior id too but has derived a different name, and must still create.
     */
    private boolean reusesPriorEntity(StackResource r, ProvisionContext ctx, String name, String attribute) {
        return ctx.isUpdate() && name.equals(priorName(r, ctx, attribute));
    }

    /**
     * The recorded name, falling back to the one embedded in the prior ARN for a resource created
     * before that attribute was stored. Batch ARNs end in {@code <kind>/<name>}, and the job
     * definition's also carries {@code :<revision>}.
     */
    private String priorName(StackResource r, ProvisionContext ctx, String attribute) {
        String recorded = r.getAttributes() != null ? r.getAttributes().get(attribute) : null;
        if (recorded != null && !recorded.isBlank()) {
            return recorded;
        }
        String priorId = ctx.priorPhysicalId();
        if (!AwsArnUtils.isArn(priorId)) {
            return null;
        }
        int slash = priorId.lastIndexOf('/');
        if (slash < 0 || slash == priorId.length() - 1) {
            return null;
        }
        String tail = priorId.substring(slash + 1);
        int colon = tail.lastIndexOf(':');
        return colon > 0 ? tail.substring(0, colon) : tail;
    }

    private ArrayNode computeEnvironmentOrder(JsonNode props, ProvisionContext ctx) {
        ArrayNode out = JsonNodeFactory.instance.arrayNode();
        if (props == null || !props.has("ComputeEnvironmentOrder")) {
            return out;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get("ComputeEnvironmentOrder"));
        if (!resolved.isArray()) {
            return out;
        }
        for (JsonNode item : resolved) {
            ObjectNode order = out.addObject();
            order.put("order", JsonNodes.asInt(item.path("Order"), 0));
            order.put("computeEnvironment", JsonNodes.asText(item.path("ComputeEnvironment"), null));
        }
        return out;
    }

    /** The scheduling policy and the two record lists of a job queue, each only when the template declares it. */
    private void putJobQueueSettings(ObjectNode req, JsonNode props, ProvisionContext ctx) {
        putResolvedText(req, "schedulingPolicyArn", props, "SchedulingPolicyArn", ctx);
        ArrayNode actions = declaredList(props, "JobStateTimeLimitActions", ctx);
        if (actions != null) {
            ArrayNode out = req.putArray("jobStateTimeLimitActions");
            for (JsonNode item : actions) {
                ObjectNode action = out.addObject();
                putIfPresent(action, "action", item.path("Action"));
                putIfPresent(action, "state", item.path("State"));
                putIfPresent(action, "reason", item.path("Reason"));
                putIfPresent(action, "maxTimeSeconds", item.path("MaxTimeSeconds"));
            }
        }
        ArrayNode services = declaredList(props, "ServiceEnvironmentOrder", ctx);
        if (services != null) {
            ArrayNode out = req.putArray("serviceEnvironmentOrder");
            for (JsonNode item : services) {
                ObjectNode order = out.addObject();
                putIfPresent(order, "serviceEnvironment", item.path("ServiceEnvironment"));
                putIfPresent(order, "order", item.path("Order"));
            }
        }
    }

    /** The resolved list a template declares for a property, or null when it declares none. */
    private ArrayNode declaredList(JsonNode props, String property, ProvisionContext ctx) {
        if (props == null || !props.has(property) || props.get(property).isNull()) {
            return null;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get(property));
        return resolved instanceof ArrayNode list ? list : null;
    }

    private static void putIfPresent(ObjectNode into, String name, JsonNode value) {
        if (!value.isMissingNode() && !value.isNull()) {
            into.set(name, value);
        }
    }

    /** A multinode job definition's node ranges, each with the container its nodes run. */
    private ObjectNode nodeProperties(JsonNode resolved) {
        ObjectNode nodes = JsonNodeFactory.instance.objectNode();
        if (resolved == null || !resolved.isObject()) {
            return nodes;
        }
        copyIfPresent(nodes, "numNodes", resolved, "NumNodes");
        copyIfPresent(nodes, "mainNode", resolved, "MainNode");
        if (resolved.get("NodeRangeProperties") instanceof ArrayNode ranges) {
            ArrayNode out = nodes.putArray("nodeRangeProperties");
            for (JsonNode item : ranges) {
                ObjectNode range = out.addObject();
                copyIfPresent(range, "targetNodes", item, "TargetNodes");
                if (item.hasNonNull("Container")) {
                    range.set("container", containerProperties(item.get("Container")));
                }
                if (item.hasNonNull("ConsumableResourceProperties")) {
                    range.set("consumableResourceProperties",
                            BatchCfnKeys.camelCased(item.get("ConsumableResourceProperties")));
                }
            }
        }
        return nodes;
    }

    private ObjectNode containerProperties(JsonNode resolved) {
        ObjectNode container = JsonNodeFactory.instance.objectNode();
        if (resolved == null || !resolved.isObject()) {
            return container;
        }
        copyIfPresent(container, "image", resolved, "Image");
        copyIfPresent(container, "command", resolved, "Command");
        copyIfPresent(container, "jobRoleArn", resolved, "JobRoleArn");
        copyIfPresent(container, "executionRoleArn", resolved, "ExecutionRoleArn");
        copyIfPresent(container, "logConfiguration", resolved, "LogConfiguration");
        copyIfPresent(container, "networkConfiguration", resolved, "NetworkConfiguration");
        copyIfPresent(container, "ephemeralStorage", resolved, "EphemeralStorage");
        if (resolved.has("ResourceRequirements") && resolved.get("ResourceRequirements").isArray()) {
            ArrayNode resources = container.putArray("resourceRequirements");
            for (JsonNode item : resolved.get("ResourceRequirements")) {
                ObjectNode requirement = resources.addObject();
                requirement.put("type", JsonNodes.asText(item.path("Type"), null));
                requirement.put("value", JsonNodes.asText(item.path("Value"), null));
            }
        }
        if (resolved.has("Environment") && resolved.get("Environment").isArray()) {
            ArrayNode env = container.putArray("environment");
            for (JsonNode item : resolved.get("Environment")) {
                ObjectNode entry = env.addObject();
                entry.put("name", JsonNodes.asText(item.path("Name"), null));
                entry.put("value", JsonNodes.asText(item.path("Value"), null));
            }
        }
        return container;
    }

    private ObjectNode retryStrategy(JsonNode resolved) {
        ObjectNode retry = JsonNodeFactory.instance.objectNode();
        if (resolved == null || !resolved.isObject()) {
            return retry;
        }
        if (resolved.has("Attempts")) {
            retry.set("attempts", resolved.get("Attempts"));
        }
        if (resolved.has("EvaluateOnExit")) {
            retry.set("evaluateOnExit", resolved.get("EvaluateOnExit"));
        }
        return retry;
    }

    private MovedTags.Calls tagCalls(String arn, String region) {
        return new MovedTags.Calls(() -> batchService.listTagsForResource(arn),
                keys -> batchService.untagResource(arn, keys), tags -> batchService.tagResource(arn, tags));
    }

    private void putTags(ObjectNode req, JsonNode props, ProvisionContext ctx) {
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (!tags.isEmpty()) {
            ObjectNode tagNode = req.putObject("tags");
            tags.forEach(tagNode::put);
        }
    }

    private void putResolvedText(ObjectNode req, String target, JsonNode props, String source,
                                 ProvisionContext ctx) {
        String value = ctx.resolveOptional(props, source);
        if (value != null) {
            req.put(target, value);
        }
    }

    /** A nested template structure, resolved and sent under the API's member names, when the template declares it. */
    private void putResolvedStructure(ObjectNode req, String target, JsonNode props, String source,
                                      ProvisionContext ctx) {
        if (props == null || !props.hasNonNull(source)) {
            return;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get(source));
        if (resolved != null && resolved.isObject()) {
            req.set(target, BatchCfnKeys.camelCased(resolved));
        }
    }

    /** A number or flag, resolved and sent as the template gave it, for the service to read. */
    private void putResolvedScalar(ObjectNode req, String target, JsonNode props, String source,
                                   ProvisionContext ctx) {
        if (props == null || !props.hasNonNull(source)) {
            return;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get(source));
        if (resolved != null && resolved.isValueNode() && !resolved.isNull()) {
            req.set(target, resolved);
        }
    }

    private void putResolvedArray(ObjectNode req, String target, JsonNode props, String source,
                                  ProvisionContext ctx) {
        if (props == null || !props.has(source) || props.get(source).isNull()) {
            return;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get(source));
        if (resolved != null && resolved.isArray()) {
            req.set(target, resolved);
        }
    }

    private void putStringMapFromObject(ObjectNode req, String target, JsonNode props, String source,
                                        ProvisionContext ctx) {
        if (props == null || !props.has(source) || props.get(source).isNull()) {
            return;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get(source));
        if (!resolved.isObject()) {
            return;
        }
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        resolved.properties().iterator().forEachRemaining(e -> out.put(e.getKey(), JsonNodes.asText(e.getValue())));
        req.set(target, out);
    }

    private void copyIfPresent(ObjectNode target, String targetName, JsonNode source, String sourceName) {
        if (source.has(sourceName) && !source.get(sourceName).isNull()) {
            target.set(targetName, source.get(sourceName));
        }
    }
}
