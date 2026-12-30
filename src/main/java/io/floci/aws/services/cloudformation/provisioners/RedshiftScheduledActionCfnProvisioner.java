package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.redshift.RedshiftScheduledActionService;
import io.floci.aws.services.redshift.model.ScheduledAction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * Provisions {@code AWS::Redshift::ScheduledAction} through the Redshift scheduled action service, so the
 * sweep pauses or resumes the cluster as it does for an action made by CreateScheduledAction. {@code Ref} is
 * the action's name, and {@code State} and {@code NextInvocations} are read as the resource is provisioned.
 * {@code ScheduledActionName} is create-only, so a new name makes a new action and the old one is deleted
 * once the update commits. Every other property updates in place through ModifyScheduledAction, which leaves
 * a member the template no longer sets as it was, as AWS's resource handler does. A rolled-back update puts
 * the prior action back. A {@code ResizeCluster} target is refused, as CreateScheduledAction refuses it.
 *
 * <p>An update that changes nothing does not run ModifyScheduledAction, as the caller was not asked for it, so what was
 * changed outside the stack stays.
 */
@ApplicationScoped
public class RedshiftScheduledActionCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::Redshift::ScheduledAction";
    static final String SNAPSHOT_ATTR = InPlaceCfnLifecycle.SNAPSHOT_ATTR;
    private static final int NEXT_INVOCATIONS = 5;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final RedshiftScheduledActionService scheduledActions;
    private final CfnResourceAccess access;

    @Inject
    public RedshiftScheduledActionCfnProvisioner(RedshiftScheduledActionService scheduledActions,
                                                 CfnResourceAccess access) {
        this.scheduledActions = scheduledActions;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public Map<String, Set<String>> commaListAttributes() {
        return Map.of(TYPE, Set.of("NextInvocations"));
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(resource);
        }
        String name = ctx.resolveOptional(props, "ScheduledActionName");
        if (name == null || name.isBlank()) {
            throw new AwsException("ValidationError", "ScheduledActionName is required.", 400);
        }
        // Read before anything changes, so a template that cannot be read changes nothing.
        ScheduledAction request = new ScheduledAction();
        request.setScheduledActionName(name);
        request.setIamRole(ctx.resolveOptional(props, "IamRole"));
        request.setSchedule(ctx.resolveOptional(props, "Schedule"));
        request.setDescription(ctx.resolveOptional(props, "ScheduledActionDescription"));
        request.setStartTime(timestamp(props, "StartTime", ctx));
        request.setEndTime(timestamp(props, "EndTime", ctx));
        applyTargetAction(request, props, ctx);
        Boolean enable = ctx.resolveOptionalBoolean(props, "Enable");
        // A stack from before this type had a provisioner holds the dispatcher's stub, which names no action.
        boolean stub = ctx.isUpdate() && CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), resource.getAttributes());
        // The name is required, so none is ever generated: the change only says whether the update replaces.
        NamedChange change = ctx.changes(TYPE, props, name, resource.getLogicalId(), 0, false,
                UnaryOperator.identity(), stub);
        boolean update = ctx.isUpdate() && !stub && !change.replaces();
        String digest = SettledValues.digest(props, ctx);
        if (update && SettledValues.unchanged(resource, props, digest, ctx)) {
            return;
        }
        if (!update) {
            ctx.requireCreate(resource, props);
        }
        ScheduledAction action = update ? modify(resource, request, enable, ctx.region())
                : create(request, enable, ctx.region());
        resource.setPhysicalId(action.getScheduledActionName());
        putAttributes(resource, action);
        SettledValues.record(resource, digest);
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    private ScheduledAction create(ScheduledAction request, Boolean enable, String region) {
        requireTarget(request, null, region);
        if (enable != null) {
            request.setEnabled(enable);
        }
        try {
            return scheduledActions.createScheduledAction(request);
        } catch (AwsException refused) {
            if ("ScheduledActionAlreadyExists".equals(refused.getErrorCode())) {
                throw CfnExceptions.alreadyExists(TYPE, request.getScheduledActionName());
            }
            throw refused;
        }
    }

    /** The action as it stood is kept once the change is made, so a later resource's failure can put it back. */
    private ScheduledAction modify(StackResource resource, ScheduledAction request, Boolean enable, String region) {
        // An action deleted outside the stack fails here with ScheduledActionNotFound, as on AWS.
        ScheduledAction prior = scheduledActions.getScheduledAction(request.getScheduledActionName());
        requireTarget(request, prior, region);
        if (Objects.equals(request.getSchedule(), prior.getSchedule())) {
            // ModifyScheduledAction restarts the count for any schedule it is given, and a stack update
            // that leaves the schedule alone must not skip an invocation that came due since the last sweep.
            request.setSchedule(null);
        }
        ScheduledAction modified = scheduledActions.modifyScheduledAction(request, enable);
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region);
        snapshot.set("held", MAPPER.valueToTree(prior));
        resource.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        return modified;
    }

    /**
     * Requires the operation that {@code action} runs on its cluster, as CreateScheduledAction and
     * ModifyScheduledAction need it of their caller. An update that leaves both as {@code held} has them needs none.
     */
    private void requireTarget(ScheduledAction action, ScheduledAction held, String region) {
        if (action.getTargetActionType() == null || held != null
                && action.getTargetActionType().equals(held.getTargetActionType())
                && Objects.equals(action.getClusterIdentifier(), held.getClusterIdentifier())) {
            return;
        }
        ObjectNode request = MAPPER.createObjectNode();
        request.putObject("TargetAction").putObject(action.getTargetActionType())
                .put("ClusterIdentifier", action.getClusterIdentifier());
        access.requireAction("redshift:" + action.getTargetActionType(), held == null
                ? "redshift:CreateScheduledAction" : "redshift:ModifyScheduledAction", request, region);
    }

    /**
     * {@code TargetAction} is a union: its one member names the action, and that member's cluster the target.
     * Which actions are supported is the service's to say.
     */
    private static void applyTargetAction(ScheduledAction request, JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.hasNonNull("TargetAction")) {
            return;
        }
        JsonNode target = ctx.engine().resolveNodeOmittingNoValue(props.get("TargetAction"));
        if (target.isMissingNode()) {
            return;
        }
        if (!target.isObject() || target.size() != 1) {
            throw new AwsException("InvalidScheduledAction", "TargetAction must set exactly one member.", 400);
        }
        Map.Entry<String, JsonNode> member = target.properties().iterator().next();
        String type = member.getKey();
        String cluster = ctx.resolveOptional(ctx.engine().resolveNode(member.getValue()), "ClusterIdentifier");
        if (cluster == null || cluster.isBlank()) {
            throw new AwsException("ValidationError",
                    "TargetAction." + type + ".ClusterIdentifier is required.", 400);
        }
        request.setTargetActionType(type);
        request.setClusterIdentifier(cluster);
    }

    /** A timestamp as AWS's resource handler reads it, with {@code Instant.parse}; null when the property is absent. */
    private static Instant timestamp(JsonNode props, String name, ProvisionContext ctx) {
        String value = ctx.resolveOptionalWritten(props, name);
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw new AwsException("ValidationError",
                    name + " must be an ISO 8601 UTC timestamp such as 2026-11-20T10:00:00Z.", 400);
        }
    }

    private void putAttributes(StackResource resource, ScheduledAction action) {
        resource.getAttributes().put("State", action.isEnabled() ? "ACTIVE" : "DISABLED");
        resource.getAttributes().put("NextInvocations", scheduledActions.upcomingInvocations(action, NEXT_INVOCATIONS)
                .stream().map(Instant::toString).collect(Collectors.joining(",")));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("Redshift scheduled action", physicalId,
                () -> scheduledActions.deleteScheduledAction(physicalId), "ScheduledActionNotFound");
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

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        SettledValues.carryFailedUndo(previous, attempted, SNAPSHOT_ATTR);
    }

    /**
     * A replacement is undone through the cleanup record, and an in-place update from the snapshot taken of it, which
     * needs the operation the action gets back as an update does. One that left no record has changed nothing.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        SettledValues.forget(resource);
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return true;
        }
        ScheduledAction prior = MAPPER.convertValue(snapshot.path("held"), ScheduledAction.class);
        requireTarget(prior, scheduledActions.getScheduledAction(prior.getScheduledActionName()),
                CfnRollback.snapshotText(snapshot, "region"));
        putAttributes(resource, scheduledActions.restoreScheduledAction(prior));
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }
}
