package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.stepfunctions.model.RoutingConfiguration;
import io.floci.aws.services.stepfunctions.model.StateMachineAlias;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::StepFunctions::StateMachineAlias}. {@code Ref} and {@code Fn::GetAtt Arn} are the
 * alias ARN. {@code Name} is create-only and generated from the logical ID when omitted; {@code Description}
 * and {@code RoutingConfiguration} update the alias in place, and a rolled-back update puts the prior
 * description and routing back. {@code DeploymentPreference} (gradual traffic shifting) is a real property of
 * the resource that Floci does not support: it is refused with a ValidationError rather than ignored, which
 * is why {@code RoutingConfiguration} is required here.
 */
@ApplicationScoped
public class StepFunctionsAliasCfnProvisioner implements CfnResourceProvisioner {
    private static final String TYPE = "AWS::StepFunctions::StateMachineAlias";
    static final String SNAPSHOT_ATTR = "__FlociStepFunctionsAliasUpdateSnapshot";
    private static final int NAME_MAX_LENGTH = 80;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final StepFunctionsService stepFunctions;

    @Inject
    public StepFunctionsAliasCfnProvisioner(StepFunctionsService stepFunctions) {
        this.stepFunctions = stepFunctions;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        if (props != null && props.hasNonNull("DeploymentPreference")) {
            throw new AwsException("ValidationError",
                    TYPE + " DeploymentPreference is not supported by Floci; use RoutingConfiguration", 400);
        }
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(resource);
        }
        Map<String, String> attributesBefore = new HashMap<>(resource.getAttributes());
        String description = ctx.resolveOptionalWritten(props, "Description");
        List<RoutingConfiguration> routing = routing(props, ctx);
        String stateMachineArn = ctx.resolveOptionalWritten(props, "StateMachineArn");
        if (stateMachineArn != null && routing.stream().anyMatch(
                route -> !route.getStateMachineVersionArn().startsWith(stateMachineArn + ":"))) {
            throw new AwsException("ValidationError",
                    TYPE + " RoutingConfiguration must name versions of StateMachineArn", 400);
        }

        // A stack from before this type had a provisioner holds the dispatcher's stub, which names no alias.
        StateMachineAlias previous = ctx.isUpdate()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), attributesBefore)
                ? findAlias(ctx.priorPhysicalId()) : null;
        String explicitName = ctx.resolveOptionalWritten(props, "Name");
        String name = explicitName != null ? explicitName
                : previous != null ? previous.getName()
                : ctx.generatePhysicalName(resource.getLogicalId(), NAME_MAX_LENGTH, false);
        StateMachineAlias alias;
        if (previous != null && previous.getName().equals(name)) {
            resource.getAttributes().put(SNAPSHOT_ATTR, MAPPER.valueToTree(previous).toString());
            alias = stepFunctions.updateStateMachineAlias(previous.getStateMachineAliasArn(),
                    description, true, routing);
        } else {
            alias = stepFunctions.createStateMachineAlias(name, description, routing);
        }
        resource.setPhysicalId(alias.getStateMachineAliasArn());
        resource.getAttributes().put("Arn", alias.getStateMachineAliasArn());
        ReplacementCleanup.record(resource, ctx, attributesBefore);
    }

    /** The alias an update starts from, or null when it was deleted outside the stack. */
    private StateMachineAlias findAlias(String arn) {
        try {
            return stepFunctions.describeStateMachineAlias(arn);
        } catch (AwsException e) {
            if ("ResourceNotFound".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    private static List<RoutingConfiguration> routing(JsonNode props, ProvisionContext ctx) {
        JsonNode raw = props == null ? null : ctx.engine().resolveNode(props.get("RoutingConfiguration"));
        if (raw == null || !raw.isArray() || raw.isEmpty()) {
            throw new AwsException("ValidationError", TYPE + " requires RoutingConfiguration", 400);
        }
        List<RoutingConfiguration> routes = new ArrayList<>();
        for (JsonNode route : raw) {
            String version = ctx.engine().resolve(route.path("StateMachineVersionArn"));
            String weight = ctx.engine().resolve(route.path("Weight"));
            try {
                routes.add(new RoutingConfiguration(version, Integer.parseInt(weight.trim())));
            } catch (NumberFormatException | NullPointerException invalid) {
                throw new AwsException("ValidationError",
                        TYPE + " RoutingConfiguration needs an integer Weight and a StateMachineVersionArn", 400);
            }
        }
        return routes;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("Step Functions state machine alias", physicalId,
                () -> stepFunctions.deleteStateMachineAlias(physicalId), "ResourceNotFound");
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

    /** The snapshot of an in-place update whose own undo failed goes to the restored resource for a retry. */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
    }

    /**
     * A replacement is undone through the cleanup record, and an in-place update from the snapshot taken before
     * it. The snapshot survives a failed restore for ContinueUpdateRollback to retry.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode raw = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (raw == null) {
            return true;
        }
        StateMachineAlias snapshot = MAPPER.convertValue(raw, StateMachineAlias.class);
        stepFunctions.updateStateMachineAlias(snapshot.getStateMachineAliasArn(),
                snapshot.getDescription(), true, snapshot.getRoutingConfiguration());
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }
}
