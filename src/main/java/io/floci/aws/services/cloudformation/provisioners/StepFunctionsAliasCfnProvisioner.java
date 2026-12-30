package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.stepfunctions.model.RoutingConfiguration;
import io.floci.aws.services.stepfunctions.model.StateMachineAlias;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Provisions {@code AWS::StepFunctions::StateMachineAlias}. {@code Ref} and {@code Fn::GetAtt Arn} are the
 * alias ARN. {@code Name} is create-only and generated from the logical ID when omitted; {@code Description}
 * and {@code RoutingConfiguration} update the alias in place, and a rolled-back update puts the prior
 * description and routing back. {@code DeploymentPreference} (gradual traffic shifting) is accepted in place of
 * {@code RoutingConfiguration}, with which it is mutually exclusive: the alias points at its
 * {@code StateMachineVersionArn} with all traffic at once. That is exact for {@code ALL_AT_ONCE} without
 * {@code Alarms}; for {@code LINEAR} and {@code CANARY} it is the end state only, without the increments over
 * {@code Interval} minutes, and {@code Alarms} are never evaluated. A stack event and a warning in the log say so
 * wherever it is not exact. See {@link #deploymentPreferenceRouting}.
 */
@ApplicationScoped
public class StepFunctionsAliasCfnProvisioner implements CfnSnapshotUndo {
    private static final Logger LOG = Logger.getLogger(StepFunctionsAliasCfnProvisioner.class);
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
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.endRollbackRetry(resource);
        CfnExceptions.refuseReadOnly(props, CfnUpdateRules.of(TYPE).readOnly());
        String description = ctx.resolveOptionalWritten(props, "Description");
        List<RoutingConfiguration> routing = routing(props, ctx);
        String stateMachineArn = ctx.resolveOptionalWritten(props, "StateMachineArn");
        if (stateMachineArn != null && routing.stream().anyMatch(
                route -> !route.getStateMachineVersionArn().startsWith(stateMachineArn + ":"))) {
            throw new AwsException("ValidationError",
                    TYPE + " RoutingConfiguration must name versions of StateMachineArn", 400);
        }

        // A stack from before this type had a provisioner holds the dispatcher's stub, which names no alias.
        boolean inPlace = ctx.isUpdate()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), resource.getAttributes())
                && !ctx.changes(TYPE, props).requiresReplacement();
        StateMachineAlias previous = inPlace ? findAlias(ctx.priorPhysicalId()) : null;
        StateMachineAlias alias;
        if (previous != null) {
            resource.getAttributes().put(SNAPSHOT_ATTR, MAPPER.valueToTree(previous).toString());
            alias = stepFunctions.updateStateMachineAlias(previous.getStateMachineAliasArn(),
                    description, true, routing);
        } else {
            String name = ctx.resolveOptionalWritten(props, "Name");
            alias = stepFunctions.createStateMachineAlias(name != null ? name
                    : ctx.generatePhysicalName(resource.getLogicalId(), NAME_MAX_LENGTH, false), description, routing);
        }
        resource.setPhysicalId(alias.getStateMachineAliasArn());
        resource.getAttributes().put("Arn", alias.getStateMachineAliasArn());
        if (inPlace && previous == null) {
            // The alias the update started from is gone, so this one is the update's to undo.
            CfnRollback.recordCreatedByUpdate(resource, ctx, SNAPSHOT_ATTR);
        }
        reportUnemulatedShift(resource, props, ctx);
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
        boolean hasPreference = props != null && props.hasNonNull("DeploymentPreference");
        boolean hasRouting = props != null && props.hasNonNull("RoutingConfiguration");
        if (hasPreference && hasRouting) {
            // "RoutingConfiguration and DeploymentPreference are mutually exclusive properties."
            throw new AwsException("ValidationError",
                    TYPE + " RoutingConfiguration and DeploymentPreference are mutually exclusive", 400);
        }
        if (hasPreference) {
            return deploymentPreferenceRouting(props.get("DeploymentPreference"), ctx);
        }
        JsonNode raw = props == null ? null : ctx.engine().resolveNode(props.get("RoutingConfiguration"));
        if (raw == null || !raw.isArray() || raw.isEmpty()) {
            throw new AwsException("ValidationError",
                    TYPE + " requires RoutingConfiguration or DeploymentPreference", 400);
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

    /**
     * The routing a {@code DeploymentPreference} ends in: all traffic to its {@code StateMachineVersionArn}, "the final
     * version to which the alias points to when the traffic shifting is complete". Floci does not shift gradually, so
     * the alias points there at once, which is exactly what {@code ALL_AT_ONCE} does without {@code Alarms} and is the
     * end state of {@code LINEAR} and {@code CANARY} without the intermediate weights, which a stack waiting out
     * {@code Interval} minutes would show on AWS. On a create, where no version is current, the alias points at the
     * named version with all traffic. {@code Alarms} are accepted and never evaluated, so a deployment is never rolled
     * back; the documentation counts a nonexistent alarm as {@code OK} too. Both gaps are tested.
     */
    private static List<RoutingConfiguration> deploymentPreferenceRouting(JsonNode preference, ProvisionContext ctx) {
        JsonNode resolved = ctx.engine().resolveNode(preference);
        String version = text(resolved, "StateMachineVersionArn");
        String type = text(resolved, "Type");
        if (version == null || version.isBlank()) {
            throw new AwsException("ValidationError",
                    TYPE + " DeploymentPreference requires StateMachineVersionArn", 400);
        }
        if (type == null || !Set.of("LINEAR", "ALL_AT_ONCE", "CANARY").contains(type)) {
            throw new AwsException("ValidationError",
                    TYPE + " DeploymentPreference Type must be LINEAR, ALL_AT_ONCE or CANARY", 400);
        }
        // The registry schema requires only StateMachineVersionArn and Type, so Percentage and Interval are checked
        // against their documented ranges when given and not required.
        checkRange(resolved, "Percentage", 1, 99);
        checkRange(resolved, "Interval", 1, 2100);
        checkAlarms(resolved.get("Alarms"));
        return List.of(new RoutingConfiguration(version, 100));
    }

    /**
     * Says, as a stack event and in the log, when a {@code LINEAR} or {@code CANARY} preference was completed at once:
     * the stack does not stay in progress for the {@code Interval} minutes a gradual deployment takes on AWS, and the
     * {@code Alarms} it names, if any, were not evaluated. {@code ALL_AT_ONCE} is exact without {@code Alarms} and says
     * nothing; with them it says the alarms were not evaluated, since AWS would roll back on one in {@code ALARM}.
     */
    private static void reportUnemulatedShift(StackResource resource, JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.hasNonNull("DeploymentPreference")) {
            return;
        }
        JsonNode preference = ctx.engine().resolveNode(props.get("DeploymentPreference"));
        String type = text(preference, "Type");
        JsonNode alarms = preference == null ? null : preference.get("Alarms");
        boolean hasAlarms = alarms != null && alarms.isArray() && !alarms.isEmpty();
        if (type == null || "ALL_AT_ONCE".equals(type) && !hasAlarms) {
            return;
        }
        String reason;
        if ("ALL_AT_ONCE".equals(type)) {
            // All at once is exact, but AWS would monitor its alarms and roll back on one in ALARM.
            reason = "ALL_AT_ONCE: the alias points at its version with all traffic at once; Alarms not evaluated";
        } else {
            String interval = text(preference, "Interval");
            reason = type + " shift" + (interval == null ? "" : " over " + interval + " minutes")
                    + " not emulated: the alias points at its version with all traffic at once"
                    + (hasAlarms ? "; Alarms not evaluated" : "");
        }
        LOG.warnv("StateMachineAlias {0}: {1}", resource.getLogicalId(), reason);
        ProvisionContext.report(ctx.progress(), resource.getPhysicalId(),
                ctx.isUpdate() ? "UPDATE_IN_PROGRESS" : "CREATE_IN_PROGRESS", reason);
    }

    /** {@code Alarms}: 1 to 100 unique alarm names of 1 to 256 characters each, as the property documents. */
    private static void checkAlarms(JsonNode alarms) {
        if (alarms == null || alarms.isNull()) {
            return;
        }
        if (!alarms.isArray() || alarms.size() < 1 || alarms.size() > 100) {
            throw new AwsException("ValidationError",
                    TYPE + " DeploymentPreference Alarms must hold from 1 to 100 alarm names", 400);
        }
        Set<String> seen = new HashSet<>();
        for (JsonNode alarm : alarms) {
            String name = alarm.isString() ? alarm.asString() : null;
            if (name == null || name.isEmpty() || name.length() > 256) {
                throw new AwsException("ValidationError",
                        TYPE + " DeploymentPreference Alarms must be alarm names of 1 to 256 characters", 400);
            }
            if (!seen.add(name)) {
                throw new AwsException("ValidationError",
                        TYPE + " DeploymentPreference Alarms must be unique: " + name, 400);
            }
        }
    }

    private static String text(JsonNode node, String member) {
        JsonNode value = node == null ? null : node.get(member);
        return value == null || value.isNull() ? null : value.asString();
    }

    private static void checkRange(JsonNode node, String member, int min, int max) {
        JsonNode value = node == null ? null : node.get(member);
        if (value == null || value.isNull()) {
            return;
        }
        int number;
        try {
            number = Integer.parseInt(value.asString().trim());
        } catch (NumberFormatException invalid) {
            number = Integer.MIN_VALUE;
        }
        if (number < min || number > max) {
            throw new AwsException("ValidationError", TYPE + " DeploymentPreference " + member
                    + " must be an integer from " + min + " to " + max, 400);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("Step Functions state machine alias", physicalId,
                () -> stepFunctions.deleteStateMachineAlias(physicalId), "ResourceNotFound");
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT_ATTR;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    /** An alias the update made because the prior one was gone is deleted; an update in place is put back. */
    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        if (CfnRollback.undoCreatedByUpdate(resource, snapshot, SNAPSHOT_ATTR, "Arn",
                (createdId, region) -> delete(TYPE, createdId, region))) {
            return;
        }
        StateMachineAlias prior = MAPPER.convertValue(snapshot, StateMachineAlias.class);
        stepFunctions.updateStateMachineAlias(prior.getStateMachineAliasArn(),
                prior.getDescription(), true, prior.getRoutingConfiguration());
    }
}
